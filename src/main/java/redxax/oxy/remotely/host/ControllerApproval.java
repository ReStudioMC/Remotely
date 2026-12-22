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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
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
    private ControllerBinding preparingBinding;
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

    private record Selection(ControllerAssociation link, Map<String, String> properties) { }

    private CompletableFuture<Selection> selected(ControllerBinding expected, String account) {
        ControllerAssociation links = expected.association();
        if (links.state() != ControllerAssociation.State.LINKED) return CompletableFuture.completedFuture(new Selection(null, Map.of()));
        return JvmAsyncBridge.toFuture(projection.client().local(expected.scope(), projection.clientId())).thenApply(local -> {
            require(expected, account);
            String environment = device.environment().name();
            ControllerAssociation link = links.forEnvironment(environment);
            Map<String, String> properties = local.profile().properties();
            String prefix = links.grantPrefix(link.resourceId());
            String linked = properties.getOrDefault(prefix + "environment", links.peer() == null ? "PRODUCTION" : environment);
            if (!environment.equals(linked)) {
                if (links.peer() != null) throw new SecurityException("The Registered Server Environment Changed");
                if (properties.containsKey(prefix + "resource") || !link.ownerId().equals(account)) return new Selection(null, properties);
            }
            if (!link.ownerId().equals(account)) throw new SecurityException("Sign In As This Server Owner");
            return new Selection(link, properties);
        });
    }

    CompletableFuture<Server> restore() {
        if (!active.getAsBoolean()) return CompletableFuture.failedFuture(new IllegalStateException("The Original Server Approval View Closed"));
        ControllerBinding expected = binding();
        String account = owner.get();
        if (account == null || account.isBlank() || expected.association().state() != ControllerAssociation.State.LINKED) return CompletableFuture.completedFuture(null);
        CompletableFuture<Server> restored = new CompletableFuture<>();
        CompletableFuture<Server> work = restoring(selected(expected, account), restored).thenCompose(selection -> selection.link() == null
                ? CompletableFuture.completedFuture(null) : restore(expected, selection, account, restored));
        work.whenComplete((server, failure) -> {
            if (failure == null) restored.complete(server);
            else restored.completeExceptionally(failure);
        });
        return restored;
    }

    private CompletableFuture<Server> restore(ControllerBinding expected, Selection selection, String account, CompletableFuture<Server> restored) {
        ControllerAssociation original = selection.link();
        return restoring(device.status(), restored).thenCompose(status -> {
            require(expected, account);
            if (status.kind() == ControllerDeviceAccess.StatusKind.UNPAIRED) return CompletableFuture.failedFuture(new IllegalStateException("The Controller Is Not Paired. Approve Server Sharing To Continue"));
            if (status.kind() == ControllerDeviceAccess.StatusKind.RECOVERY) return CompletableFuture.failedFuture(new IllegalStateException(status.detail()));
            requireOwner(status.snapshot(), account);
            return existing(expected, original, status.snapshot(), selection.properties(), restored).thenCompose(valid -> {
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
        if (preparing != null && !preparing.isDone()) {
            if (expected.equals(preparingBinding)) return preparing;
            return CompletableFuture.failedFuture(new IllegalStateException("Wait For The Current Server Sharing Preparation"));
        }
        String account = owner.get();
        if (account == null || account.isBlank()) return CompletableFuture.failedFuture(new IllegalStateException("Sign In To Share This Server"));
        ControllerAssociation original = expected.association();
        if (original.kind() != ControllerAssociation.ResourceKind.SERVER) {
            return CompletableFuture.failedFuture(new SecurityException("The Registered Server Owner Changed"));
        }
        CompletableFuture<Hosting> result = new CompletableFuture<>();
        preparing = result;
        preparingBinding = expected;
        Function<Consent, CompletableFuture<Boolean>> recoveryApproval = proposal -> {
            requirePreparation(result);
            CompletableFuture<Boolean> answer = consent.apply(proposal);
            result.whenComplete((value, failure) -> { if (result.isCancelled()) answer.cancel(false); });
            return answer.thenApply(accepted -> { requirePreparation(result); return accepted; });
        };
        CompletableFuture<Server> registration;
        try { registration = selected(expected, account).thenCompose(selection -> {
            ControllerAssociation link = selection.link();
            requirePreparation(result);
            require(expected, account);
            return JvmAsyncBridge.toFuture(link != null ? cloud.server(link.resourceId())
                    : cloud.register(new Registration(original.sourceId(), original.source().name(), name))).thenApply(server -> {
                if (link != null && !link.resourceId().equals(server.id()) || link == null && original.contains(server.id())) throw new SecurityException("The Registered Server Association Changed");
                return server;
            });
        }); }
        catch (Throwable failure) { registration = CompletableFuture.failedFuture(failure); }
        CompletableFuture<Server> registering = registration;
        CompletableFuture<Hosting> work = registration.thenCompose(server -> {
            requirePreparation(result);
            require(expected, account);
            if (!account.equals(server.ownerId()) || !original.sourceId().equals(server.sourceId()) || !original.source().name().equals(server.kind())) throw new SecurityException("The Registered Server Association Changed");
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
            }).thenCompose(committed -> {
                requirePreparation(result);
                requireCommit(expected, registered, committed);
                return JvmAsyncBridge.toFuture(cloud.enableAlways(server, () -> {
                    requirePreparation(result);
                    require(committed, account);
                })).orTimeout(30, TimeUnit.SECONDS).thenApply(enabled -> new Hosting(expected, committed, enabled));
            });
        });
        work.whenComplete((receipt, failure) -> {
            if (failure == null) result.complete(receipt);
            else result.completeExceptionally(failure);
        });
        result.whenComplete((receipt, failure) -> {
            if (result.isCancelled()) { registering.cancel(false); work.cancel(false); }
            synchronized (ControllerApproval.this) {
                if (preparing == result) {
                    preparing = null;
                    preparingBinding = null;
                }
            }
        });
        return result;
    }

    private static void requirePreparation(CompletableFuture<Hosting> result) {
        if (result.isDone()) throw new CancellationException("Server Sharing Preparation Ended");
    }

    private void requireCommit(ControllerBinding expected, ControllerAssociation registered, ControllerBinding committed) {
        if (!active.getAsBoolean() || !registered.ownerId().equals(owner.get()) || peer != null && !peer.current()
                || !committed.equals(binding()) || !committed.association().forEnvironment(device.environment().name()).equals(registered)
                || expected.kind() != committed.kind() || !expected.profileId().equals(committed.profileId()) || !expected.instanceId().equals(committed.instanceId())
                || !expected.scope().serviceId().equals(committed.scope().serviceId()) || !expected.scope().epoch().equals(committed.scope().epoch())
                || !expected.scope().workspaceId().equals(committed.scope().workspaceId()) || !expected.scope().requestNamespace().equals(committed.scope().requestNamespace())) {
            throw new SecurityException("The Original Server Sharing Commit Changed");
        }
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
        if (!expected.association().contains(registered.resourceId())) return CompletableFuture.completedFuture(false);
        return selected(expected, registered.ownerId()).thenCompose(selection -> {
            if (!registered.equals(selection.link())) throw new SecurityException("The Registered Server Association Changed");
            return existing(expected, registered, snapshot, selection.properties(), null);
        });
    }

    private CompletableFuture<Boolean> existing(ControllerBinding expected, ControllerAssociation registered, ControllerDeviceFeature.Snapshot snapshot,
                                                Map<String, String> properties, CompletableFuture<Server> restored) {
        String prefix = expected.association().grantPrefix(registered.resourceId());
        String id = properties.get(prefix + "id");
        String revision = properties.get(prefix + "revision");
        if (id == null || revision == null) return CompletableFuture.completedFuture(false);
        ControllerDeviceFeature.Grant exact = snapshot.grants().stream().filter(grant -> grant.id().equals(id) && grant.revision().equals(revision)
                && grant.resourceId().equals(registered.resourceId()) && grant.scope().equals("HOST_COLLABORATION")).findFirst()
                .orElseThrow(() -> new SecurityException("The Original Hosting Grant Needs Recovery"));
        if (!snapshot.device().ownerId().toString().equals(properties.get(prefix + "owner"))
                || !snapshot.device().deviceId().toString().equals(properties.get(prefix + "device"))
                || !registered.resourceId().equals(properties.get(prefix + "resource"))) throw new SecurityException("The Original Hosting Device Changed");
        return restoring(device.hosting(UUID.fromString(exact.id()), exact.revision()), restored).thenApply(host -> {
            require(expected, registered.ownerId());
            if (!host.deviceId().equals(snapshot.device().deviceId()) || !host.ownerId().equals(snapshot.device().ownerId())
                    || !host.grantId().toString().equals(id) || !host.grantRevision().equals(revision) || !host.resourceId().equals(registered.resourceId())) throw new SecurityException("The Original Hosting Grant Changed");
            return true;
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
