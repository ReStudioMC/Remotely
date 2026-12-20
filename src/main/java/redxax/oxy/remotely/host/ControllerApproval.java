package redxax.oxy.remotely.host;

import restudio.rebase.collaboration.ServerCollaborationClient;
import restudio.rebase.collaboration.ServerCollaborationModels.Registration;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerProducts;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class ControllerApproval {
    static final long APPROVAL_DAYS = 90;
    record Consent(String title, String description, String server, String access, Instant expires, String accountService) {}
    record Hosting(ControllerBinding original, ControllerBinding committed, Server server) {}
    private final ControllerProjection projection;
    private final String workspace;
    private final SshControllerConnection peer;
    private final ServerCollaborationClient cloud;
    private final AsyncReStudioApiClient api;
    private final ControllerOwnerPairing pairing;
    private final Supplier<String> owner;
    private final Function<Consent, CompletableFuture<Boolean>> consent;
    private final ControllerDeviceClient device;
    private final BooleanSupplier active;
    private final Map<ControllerBinding, CompletableFuture<Hosting>> admitted = new HashMap<>();
    private CompletableFuture<Hosting> preparing;

    ControllerApproval(ControllerProjection projection, String workspace, SshControllerConnection peer, ServerCollaborationClient cloud,
                       AsyncReStudioApiClient api, Supplier<String> owner, Function<Consent, CompletableFuture<Boolean>> consent, BooleanSupplier active, ReStudioEnvironment environment) {
        this.projection = Objects.requireNonNull(projection);
        this.workspace = Objects.requireNonNull(workspace);
        this.peer = peer;
        this.cloud = Objects.requireNonNull(cloud);
        this.api = Objects.requireNonNull(api);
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
        CompletableFuture<Server> restored = new CompletableFuture<>();
        CompletableFuture<Server> work = restoring(device.status(), restored).thenCompose(status -> {
            require(expected, account);
            if (status.kind() == ControllerDeviceAccess.StatusKind.UNPAIRED) return CompletableFuture.failedFuture(new IllegalStateException("The Controller Is Not Paired. Approve Server Sharing To Continue"));
            if (status.kind() == ControllerDeviceAccess.StatusKind.RECOVERY) return CompletableFuture.failedFuture(new IllegalStateException(status.detail()));
            requireOwner(status.snapshot(), account);
            return existing(expected, original, status.snapshot(), restored).thenCompose(valid -> {
                require(expected, account);
                if (!valid) return CompletableFuture.failedFuture(new IllegalStateException("The Original Hosting Grant Is Missing. Approve Server Sharing To Continue"));
                return restoring(JvmAsyncBridge.toFuture(cloud.server(original.resourceId())), restored).thenApply(server -> {
                    require(expected, account);
                    if (!account.equals(server.ownerId()) || !original.resourceId().equals(server.id())
                            || !original.sourceId().equals(server.sourceId()) || !original.source().name().equals(server.kind())) {
                        throw new SecurityException("The Registered Server Association Changed");
                    }
                    return server;
                });
            });
        });
        work.whenComplete((server, failure) -> {
            if (failure == null) restored.complete(server);
            else restored.completeExceptionally(failure);
        });
        return restored;
    }

    private static <T> CompletableFuture<T> restoring(CompletableFuture<T> request, CompletableFuture<Server> restored) {
        if (restored == null) return request;
        restored.whenComplete((server, failure) -> { if (restored.isCancelled()) request.cancel(false); });
        return request.thenApply(value -> {
            if (restored.isDone()) throw new CancellationException("The Original Collaboration Restoration Ended");
            return value;
        });
    }

    synchronized CompletableFuture<Hosting> approveSharing(String name) {
        if (!active.getAsBoolean()) return CompletableFuture.failedFuture(new IllegalStateException("The Original Server Approval View Closed"));
        ControllerBinding expected = binding();
        CompletableFuture<Hosting> current = admitted.get(expected);
        if (current != null && !current.isCompletedExceptionally()) return current;
        if (preparing != null && !preparing.isDone()) return CompletableFuture.failedFuture(new IllegalStateException("Wait For The Current Server Sharing Preparation"));
        String account = owner.get();
        if (account == null || account.isBlank()) return CompletableFuture.failedFuture(new IllegalStateException("Sign In To Share This Server"));
        ControllerAssociation original = expected.association();
        if (original.kind() != ControllerAssociation.ResourceKind.SERVER || original.state() == ControllerAssociation.State.LINKED && !original.ownerId().equals(account)) {
            return CompletableFuture.failedFuture(new SecurityException("The Registered Server Owner Changed"));
        }
        CompletableFuture<Hosting> result = new CompletableFuture<>();
        preparing = result;
        admitted.put(expected, result);
        Function<Consent, CompletableFuture<Boolean>> recoveryApproval = proposal -> {
            requirePreparation(result);
            CompletableFuture<Boolean> answer = consent.apply(proposal);
            result.whenComplete((value, failure) -> { if (result.isCancelled()) answer.cancel(false); });
            return answer.thenApply(accepted -> { requirePreparation(result); return accepted; });
        };
        CompletableFuture<Server> registration;
        try { registration = JvmAsyncBridge.toFuture(original.state() == ControllerAssociation.State.LINKED
                ? cloud.server(original.resourceId()) : cloud.register(new Registration(original.sourceId(), original.source().name(), name))); }
        catch (Throwable failure) { registration = CompletableFuture.failedFuture(failure); }
        CompletableFuture<Server> registering = registration;
        CompletableFuture<Hosting> work = registration.thenCompose(server -> {
            requirePreparation(result);
            require(expected, account);
            if (!account.equals(server.ownerId()) || !original.sourceId().equals(server.sourceId()) || !original.source().name().equals(server.kind())
                    || original.state() == ControllerAssociation.State.LINKED && !original.resourceId().equals(server.id())) throw new SecurityException("The Registered Server Association Changed");
            ControllerAssociation registered = new ControllerAssociation(ControllerAssociation.State.LINKED, original.source(), original.kind(), server.id(), original.sourceId(), account);
            return device.status().thenCompose(status -> {
                requirePreparation(result);
                require(expected, account);
                if (status.kind() == ControllerDeviceAccess.StatusKind.UNPAIRED) return pairHosting(expected, registered, result).thenCompose(grant -> {
                    requirePreparation(result);
                    return link(expected, registered, grant);
                });
                CompletableFuture<ControllerDeviceFeature.Snapshot> opened = status.kind() == ControllerDeviceAccess.StatusKind.RECOVERY
                        ? recover(expected, account, status, "Preparing Sharing For " + name, recoveryApproval, (prior, plan) -> {
                            requirePreparation(result);
                            return account.equals(plan.ownerId()) && registered.resourceId().equals(prior.resourceId())
                                    && registered.resourceId().equals(plan.resourceId()) && prior.peerId().equals(plan.replacementPeerId())
                                    && prior.fingerprint().equals(plan.fingerprint()) && onlyHostingScope(prior.scopes()) && onlyHostingScope(plan.scopes());
                        }) : CompletableFuture.completedFuture(status.snapshot());
                return opened.thenCompose(snapshot -> {
                    requirePreparation(result);
                    require(expected, account);
                    requireOwner(snapshot, account);
                    if (status.kind() == ControllerDeviceAccess.StatusKind.RECOVERY) {
                        List<ControllerDeviceFeature.Grant> grants = snapshot.grants().stream()
                                .filter(grant -> grant.resourceId().equals(registered.resourceId()) && "HOST_COLLABORATION".equals(grant.scope())).toList();
                        if (grants.size() > 1) return CompletableFuture.failedFuture(new SecurityException("The Recovered Hosting Grant Is Ambiguous"));
                        if (grants.size() == 1) return link(expected, registered, new ControllerOwnerPairing.Granted(snapshot.device(), grants.getFirst()));
                    }
                    return existing(expected, registered, snapshot).thenCompose(valid -> {
                        requirePreparation(result);
                        return valid ? CompletableFuture.completedFuture(expected) : grantHosting(expected, registered, snapshot.device(), result);
                    });
                });
            }).thenApply(committed -> hosted(expected, registered, server, committed));
        });
        work.whenComplete((receipt, failure) -> {
            if (failure == null) result.complete(receipt);
            else result.completeExceptionally(failure);
        });
        result.whenComplete((receipt, failure) -> {
            if (result.isCancelled()) { registering.cancel(false); work.cancel(false); }
            if (failure != null) return;
            synchronized (ControllerApproval.this) {
                ControllerBinding committed;
                try { committed = binding(); }
                catch (RuntimeException closed) { return; }
                if (active.getAsBoolean() && account.equals(owner.get()) && committed.equals(receipt.committed())) {
                    admitted.put(committed, CompletableFuture.completedFuture(new Hosting(committed, committed, receipt.server())));
                }
            }
        });
        return result;
    }

    private static void requirePreparation(CompletableFuture<Hosting> result) {
        if (result.isCancelled()) throw new CancellationException("Server Sharing Preparation Was Cancelled");
    }

    private Hosting hosted(ControllerBinding expected, ControllerAssociation registered, Server server, ControllerBinding committed) {
        if (!active.getAsBoolean() || !registered.ownerId().equals(owner.get()) || peer != null && !peer.current()
                || !committed.equals(binding()) || !committed.association().equals(registered)
                || expected.kind() != committed.kind() || !expected.profileId().equals(committed.profileId()) || !expected.instanceId().equals(committed.instanceId())
                || !expected.scope().serviceId().equals(committed.scope().serviceId()) || !expected.scope().epoch().equals(committed.scope().epoch())
                || !expected.scope().workspaceId().equals(committed.scope().workspaceId()) || !expected.scope().requestNamespace().equals(committed.scope().requestNamespace())) {
            throw new SecurityException("The Original Server Sharing Commit Changed");
        }
        return new Hosting(expected, committed, server);
    }

    CompletableFuture<ControllerProxy.Grant> proxy(ControllerBinding expected, String name, Connection selected, boolean startApproved) {
        if (!active.getAsBoolean()) return CompletableFuture.failedFuture(new IllegalStateException("The Original Server Approval View Closed"));
        String account = owner.get();
        if (account == null || account.isBlank()) return CompletableFuture.failedFuture(new IllegalStateException("Sign In To Start ReProxy"));
        ControllerAssociation original = expected.association();
        if (original.kind() != ControllerAssociation.ResourceKind.SERVER
                || !original.sourceId().equals(ControllerProducts.instanceSource("remotely", original.source(), expected.instanceId()).id())
                || selected == null || selected.binding() == null || !"LOCAL".equals(selected.binding().kind())
                || !expected.instanceId().equals(selected.binding().instanceId()) || !"READY".equals(selected.binding().readiness())
                || !"ENABLED".equals(selected.desiredState())) {
            return CompletableFuture.failedFuture(new SecurityException("Choose This Server's ReProxy Connection"));
        }
        require(expected, account);
        ControllerDeviceFeature.ScopeApproval scope = new ControllerDeviceFeature.ScopeApproval(UUID.randomUUID().toString(), "REPROXY_CONNECT", selected.id(), selected.binding().id());
        Function<Consent, CompletableFuture<Boolean>> approval = proposal -> {
            require(expected, account);
            return consent.apply(proposal).thenApply(accepted -> {
                require(expected, account);
                return accepted;
            });
        };
        Function<String, CompletableFuture<Boolean>> approveProxy = expiry -> approval.apply(proposal("Approve ReProxy",
                "Allow This Controller To Start ReProxy For This Server.", name, selected.address() == null ? "ReProxy" : selected.address().publicHost(), expiry));
        CompletableFuture<ControllerDeviceFeature.Status> deviceStatus = device.status();
        return JvmAsyncBridge.toFuture(cloud.register(new Registration(original.sourceId(), original.source().name(), name))).thenCompose(server -> {
            require(expected, account);
            if (!account.equals(server.ownerId()) || !original.sourceId().equals(server.sourceId()) || !original.source().name().equals(server.kind())) {
                throw new SecurityException("The Registered Server Association Changed");
            }
            ControllerAssociation registered = new ControllerAssociation(ControllerAssociation.State.LINKED, original.source(), original.kind(), server.id(), original.sourceId(), account);
            return deviceStatus.thenCompose(status -> {
                require(expected, account);
                return switch (status.kind()) {
                    case UNPAIRED -> pairDevice(expected, registered, List.of(scope), plan -> {
                        require(expected, account);
                        if (!account.equals(plan.ownerId()) || !registered.resourceId().equals(plan.resourceId())
                                || !List.of(scope).equals(plan.scopes()) || plan.replacementPeerId() != null) {
                            throw new SecurityException("The Requested ReProxy Enrollment Changed");
                        }
                        return startApproved ? CompletableFuture.completedFuture(true) : approveProxy.apply(plan.expiresAt());
                    }).thenApply(snapshot -> {
                        requireOwner(snapshot, account);
                        ControllerDeviceFeature.Grant grant = snapshot.grants().stream().filter(value -> value.id().equals(scope.grantId()) && matchesProxy(value, registered, scope))
                                .findFirst().orElseThrow(() -> new SecurityException("The Approved ReProxy Grant Is Missing"));
                        return new ControllerOwnerPairing.Granted(snapshot.device(), grant);
                    });
                    case RECOVERY -> recover(expected, account, status, "Connecting " + name + " Through ReProxy", approval, (prior, plan) -> startApproved
                            && account.equals(plan.ownerId()) && registered.resourceId().equals(prior.resourceId()) && registered.resourceId().equals(plan.resourceId())
                            && prior.peerId().equals(plan.replacementPeerId()) && prior.fingerprint().equals(plan.fingerprint())
                            && exactProxyScope(prior.scopes(), scope) && exactProxyScope(plan.scopes(), scope))
                            .thenCompose(snapshot -> proxyGrant(expected, registered, scope, snapshot, startApproved, approveProxy));
                    case READY -> proxyGrant(expected, registered, scope, status.snapshot(), startApproved, approveProxy);
                };
            }).thenApply(granted -> {
                require(expected, account);
                if (!account.equals(granted.device().ownerId().toString()) || !matchesProxy(granted.grant(), registered, scope)) {
                    throw new SecurityException("The Approved ReProxy Grant Changed");
                }
                return new ControllerProxy.Grant(granted.grant().id(), granted.grant().revision(), granted.device().deviceId().toString(),
                        granted.device().revision(), registered.resourceId(), device.environment().name());
            });
        });
    }

    private CompletableFuture<ControllerOwnerPairing.Granted> proxyGrant(ControllerBinding expected, ControllerAssociation registered,
            ControllerDeviceFeature.ScopeApproval scope, ControllerDeviceFeature.Snapshot snapshot, boolean startApproved,
            Function<String, CompletableFuture<Boolean>> approveProxy) {
        require(expected, registered.ownerId());
        requireOwner(snapshot, registered.ownerId());
        var existing = snapshot.grants().stream().filter(grant -> matchesProxy(grant, registered, scope))
                .max(Comparator.comparing((ControllerDeviceFeature.Grant grant) -> Instant.parse(grant.expiresAt())).thenComparing(ControllerDeviceFeature.Grant::id));
        var current = existing.isEmpty() ? CompletableFuture.completedFuture(false) : pairing.currentProxyGrant(snapshot.device(), existing.get());
        return current.thenCompose(valid -> {
            require(expected, registered.ownerId());
            if (valid) return CompletableFuture.completedFuture(new ControllerOwnerPairing.Granted(snapshot.device(), existing.orElseThrow()));
            return deadline(expected, registered.ownerId()).thenCompose(expires -> pairing.grant(device, registered, scope, expires, plan -> {
                require(expected, registered.ownerId());
                if (!snapshot.device().deviceId().toString().equals(plan.deviceId()) || !snapshot.device().revision().equals(plan.deviceRevision())
                        || !registered.resourceId().equals(plan.resourceId()) || !scope.grantId().equals(plan.id()) || !scope.scope().equals(plan.scope())
                        || !scope.connectionId().equals(plan.connectionId()) || !scope.bindingId().equals(plan.bindingId())) {
                    throw new SecurityException("The Requested ReProxy Grant Changed");
                }
                return startApproved ? CompletableFuture.completedFuture(true) : approveProxy.apply(plan.expiresAt());
            }));
        });
    }

    private static boolean exactProxyScope(List<ControllerDeviceFeature.ScopeApproval> scopes, ControllerDeviceFeature.ScopeApproval expected) {
        return scopes.size() == 1 && expected.scope().equals(scopes.getFirst().scope())
                && expected.connectionId().equals(scopes.getFirst().connectionId()) && expected.bindingId().equals(scopes.getFirst().bindingId());
    }

    private static boolean matchesProxy(ControllerDeviceFeature.Grant grant, ControllerAssociation registered, ControllerDeviceFeature.ScopeApproval scope) {
        return registered.resourceId().equals(grant.resourceId()) && scope.scope().equals(grant.scope()) && scope.connectionId().equals(grant.connectionId())
                && scope.bindingId().equals(grant.bindingId()) && Instant.parse(grant.expiresAt()).isAfter(Instant.now());
    }

    private CompletableFuture<Boolean> existing(ControllerBinding expected, ControllerAssociation registered, ControllerDeviceFeature.Snapshot snapshot) {
        return existing(expected, registered, snapshot, null);
    }

    private CompletableFuture<Boolean> existing(ControllerBinding expected, ControllerAssociation registered, ControllerDeviceFeature.Snapshot snapshot, CompletableFuture<Server> restored) {
        if (expected.association().state() != ControllerAssociation.State.LINKED) return CompletableFuture.completedFuture(false);
        return restoring(JvmAsyncBridge.toFuture(projection.client().local(expected.scope(), projection.clientId())), restored).thenCompose(local -> {
            require(expected, registered.ownerId());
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
            return restoring(device.hosting(UUID.fromString(exact.id()), exact.revision()), restored).thenApply(host -> {
                require(expected, registered.ownerId());
                if (!host.deviceId().equals(snapshot.device().deviceId()) || !host.ownerId().equals(snapshot.device().ownerId())
                        || !host.grantId().toString().equals(id) || !host.grantRevision().equals(revision) || !host.resourceId().equals(registered.resourceId())) throw new SecurityException("The Original Hosting Grant Changed");
                return true;
            });
        });
    }

    private CompletableFuture<ControllerBinding> grantHosting(ControllerBinding expected, ControllerAssociation registered,
            ControllerDeviceAccess.Identity hostingDevice, CompletableFuture<Hosting> result) {
        require(expected, registered.ownerId());
        ControllerDeviceFeature.ScopeApproval scope = new ControllerDeviceFeature.ScopeApproval(UUID.randomUUID().toString(), "HOST_COLLABORATION", null, null);
        return deadline(expected, registered.ownerId()).thenCompose(expires -> pairing.grant(device, registered, scope, expires, plan -> {
            requirePreparation(result);
            require(expected, registered.ownerId());
            if (!hostingDevice.deviceId().toString().equals(plan.deviceId()) || !hostingDevice.revision().equals(plan.deviceRevision())
                    || !registered.resourceId().equals(plan.resourceId()) || !scope.grantId().equals(plan.id()) || !scope.scope().equals(plan.scope())
                    || plan.connectionId() != null || plan.bindingId() != null) throw new SecurityException("The Requested Sharing Grant Changed");
            return CompletableFuture.completedFuture(true);
        })).thenCompose(granted -> { requirePreparation(result); return link(expected, registered, granted); });
    }

    private static boolean onlyHostingScope(List<ControllerDeviceFeature.ScopeApproval> scopes) {
        return scopes.size() == 1 && "HOST_COLLABORATION".equals(scopes.getFirst().scope())
                && scopes.getFirst().connectionId() == null && scopes.getFirst().bindingId() == null;
    }

    private CompletableFuture<ControllerDeviceFeature.Snapshot> recover(ControllerBinding expected, String account, ControllerDeviceFeature.Status status, String action,
            Function<Consent, CompletableFuture<Boolean>> approval, BiPredicate<ControllerDeviceFeature.Approval, ControllerOwnerPairing.Plan> startApproved) {
        return device.pairingStatus().thenCompose(pending -> {
            require(expected, account);
            ControllerDeviceFeature.Approval prior = pending.approval();
            if (prior == null || pending.acknowledged()) {
                String reason = status.detail();
                if (reason == null || reason.isBlank()) reason = "Controller Pairing Requires Recovery";
                if ("Controller Device Authorization Was Rejected".equals(reason)) reason += ". Update The Controller And Try Again";
                return CompletableFuture.failedFuture(new IllegalStateException(reason));
            }
            if (!account.equals(prior.ownerId())) return CompletableFuture.failedFuture(new SecurityException("The Unfinished Controller Approval Belongs To Another Account"));
            return JvmAsyncBridge.toFuture(cloud.server(prior.resourceId())).thenCompose(server -> {
                require(expected, account);
                if (!account.equals(server.ownerId()) || !prior.resourceId().equals(server.id())
                        || !expected.association().source().name().equals(server.kind())) throw new SecurityException("The Original Controller Enrollment Changed");
                ControllerAssociation original = new ControllerAssociation(ControllerAssociation.State.LINKED, expected.association().source(),
                        ControllerAssociation.ResourceKind.SERVER, server.id(), server.sourceId(), account);
                List<ControllerDeviceFeature.ScopeApproval> scopes = prior.scopes().stream().map(scope ->
                        new ControllerDeviceFeature.ScopeApproval(UUID.randomUUID().toString(), scope.scope(), scope.connectionId(), scope.bindingId())).toList();
                return pairDevice(expected, original, scopes, plan -> {
                    if (!prior.peerId().equals(plan.replacementPeerId())) throw new SecurityException("The Original Controller Enrollment Changed");
                    require(expected, account);
                    if (startApproved.test(prior, plan)) return CompletableFuture.completedFuture(true);
                    return approval.apply(proposal("Recover Controller Approval",
                            "Recover The Unfinished Approval For This Server Before " + action + ". The Original Controller And Approved Access Must Match.",
                            server.name(), access(scopes), plan.expiresAt()));
                });
            });
        });
    }

    private void requireOwner(ControllerDeviceFeature.Snapshot snapshot, String account) {
        if (snapshot == null || !snapshot.device().ownerId().toString().equals(account)) throw new SecurityException("The Controller Belongs To Another Account");
    }

    private CompletableFuture<ControllerOwnerPairing.Granted> pairHosting(ControllerBinding expected, ControllerAssociation registered,
            CompletableFuture<Hosting> result) {
        ControllerDeviceFeature.ScopeApproval scope = new ControllerDeviceFeature.ScopeApproval(UUID.randomUUID().toString(), "HOST_COLLABORATION", null, null);
        List<ControllerDeviceFeature.ScopeApproval> scopes = List.of(scope);
        return pairDevice(expected, registered, scopes, plan -> {
            requirePreparation(result);
            require(expected, registered.ownerId());
            if (!registered.ownerId().equals(plan.ownerId()) || !registered.resourceId().equals(plan.resourceId())
                    || !scopes.equals(plan.scopes()) || plan.replacementPeerId() != null) throw new SecurityException("The Requested Sharing Enrollment Changed");
            return CompletableFuture.completedFuture(true);
        }).thenApply(snapshot -> {
            require(expected, registered.ownerId());
            requireOwner(snapshot, registered.ownerId());
            ControllerDeviceFeature.Grant grant = snapshot.grants().stream().filter(value -> value.id().equals(scope.grantId()) && value.scope().equals(scope.scope())
                    && value.resourceId().equals(registered.resourceId())).findFirst().orElseThrow(() -> new SecurityException("The Approved Hosting Grant Is Missing"));
            return new ControllerOwnerPairing.Granted(snapshot.device(), grant);
        });
    }

    private CompletableFuture<ControllerDeviceFeature.Snapshot> pairDevice(ControllerBinding expected, ControllerAssociation registered,
            List<ControllerDeviceFeature.ScopeApproval> scopes, Function<ControllerOwnerPairing.Plan, CompletableFuture<Boolean>> approve) {
        require(expected, registered.ownerId());
        return deadline(expected, registered.ownerId()).thenCompose(expires -> peer == null
                ? pairing.pairLocal(projection, device, this::binding, registered, scopes, expires, approve)
                : pairing.pair(peer, device, this::binding, () -> projection.feature(workspace, "device").revision(), registered, scopes, expires, approve));
    }

    private CompletableFuture<ControllerBinding> link(ControllerBinding expected, ControllerAssociation registered, ControllerOwnerPairing.Granted grant) {
        require(expected, registered.ownerId());
        return pairing.link(projection, device, expected, registered, UUID.fromString(grant.grant().id()), grant.grant().revision(), grant.device().deviceId()).thenApply(linked -> linked.binding());
    }

    private void require(ControllerBinding expected, String account) {
        if (!active.getAsBoolean() || !expected.equals(binding()) || !Objects.equals(account, owner.get()) || peer != null && !peer.current()) throw new SecurityException("The Controller Or Signed In Owner Changed");
    }

    void requireCurrent(ControllerBinding expected) {
        String account = owner.get();
        if (account == null || account.isBlank()) throw new SecurityException("Sign In To Start ReProxy");
        require(expected, account);
    }

    private Consent proposal(String title, String description, String server, String access, String expires) {
        return new Consent(title, description, server, access, Instant.parse(expires), accountService(device.environment()));
    }

    ReStudioEnvironment environment() { return device.environment(); }

    static String accountService(ReStudioEnvironment environment) {
        return environment == ReStudioEnvironment.DEVELOPMENT ? "ReStudio Dev" : "ReStudio";
    }

    private static String access(List<ControllerDeviceFeature.ScopeApproval> scopes) {
        return String.join(", ", scopes.stream().map(scope -> scope.scope().equals("HOST_COLLABORATION")
                ? "Host Collaboration" : "Connect Through ReProxy (" + scope.connectionId() + ")").toList());
    }

    private CompletableFuture<Instant> deadline(ControllerBinding expected, String account) {
        return JvmAsyncBridge.toFuture(api.controllerApprovalDeadline(() -> {
            require(expected, account);
            return true;
        }));
    }
}
