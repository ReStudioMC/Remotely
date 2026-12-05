package redxax.oxy.remotely.android;

import com.google.gson.Gson;
import restudio.rebase.collaboration.ControllerCollaborationTransport.Device;
import restudio.rebase.collaboration.ServerCollaborationClient;
import restudio.rebase.collaboration.ServerCollaborationModels.Registration;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerAssociationAdmission;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerClient;
import restudio.rebase.controller.ControllerFeature;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerProfile;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.restudio.api.AsyncReStudioApiClient;
import restudio.rescreen.platform.Async;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class AndroidSshSharing {
    private static final Gson JSON = new Gson();
    private static final String HOST = "HOST_COLLABORATION";
    private static final String DEVICE = "/controller/features/device/";
    private static final String ACCOUNT = "/controller-device/";

    private record Environment(String environment) { }
    private record Identity(UUID deviceId, UUID ownerId, String revision) { }
    private record Grant(String id, String revision, String resourceId, String scope, String connectionId, String bindingId, String expiresAt) { }
    private record Snapshot(Identity device, List<Grant> grants) { }
    private record Status(String kind, Snapshot snapshot, String detail) { }
    private record Scope(String grantId, String scope, String connectionId, String bindingId) { }
    private record Approval(String ownerId, String peerId, String fingerprint, String resourceId, List<Scope> scopes, String expiresAt, String replacementPeerId) { }
    private record Pending(Approval approval, boolean acknowledged) { }
    private record Issue(String pairingCode, String pairingExpiresAt, String peerId, String fingerprint, String resourceId, List<Scope> scopes, String expiresAt, String replacementPeerId) {
        @Override public String toString() { return "Controller Pairing Issue"; }
    }
    private record Pairing(String pairingCode, Approval approval, String environment) {
        @Override public String toString() { return "Controller Pairing Completion"; }
    }
    private record GrantPlan(String id, String deviceId, String deviceRevision, String resourceId, String scope, String connectionId, String bindingId, String expiresAt) { }
    private record GrantReply(String id, String ownerId, String deviceId, String resourceId, String scope, String connectionId, String bindingId, String revision, String expiresAt, String revokedAt) { }
    private record Hosting(String grantId, String grantRevision, String environment) { }
    private record Admission(UUID grantId, String grantRevision, UUID deviceId, ControllerAssociation association, String environment) { }
    private record Admitted(Snapshot snapshot, ControllerAssociationAdmission association, Device hostingGrant) { }

    private final ControllerClient controller;
    private final ControllerTransport transport;
    private final ControllerBinding original;
    private final String clientId;
    private final String fingerprint;
    private final String environment;
    private final AsyncReStudioApiClient api;
    private final BooleanSupplier active;
    private final Consumer<ControllerAssociation> approved;
    private final Consumer<ControllerWorkspace> committed;

    AndroidSshSharing(ControllerClient controller, ControllerTransport transport, ControllerBinding original, String clientId,
                      String fingerprint, String environment, AsyncReStudioApiClient api, BooleanSupplier active,
                      Consumer<ControllerAssociation> approved, Consumer<ControllerWorkspace> committed) {
        this.controller = controller;
        this.transport = transport;
        this.original = original;
        this.clientId = clientId;
        this.fingerprint = fingerprint;
        this.environment = environment;
        this.api = api;
        this.active = active;
        this.approved = approved;
        this.committed = committed;
    }

    Async<Server> restore(ServerCollaborationClient cloud) {
        ControllerAssociation linked = original.association();
        return exact(linked).thenCompose(workspace -> controller.local(workspace.scope(), clientId).thenCompose(local -> {
            check();
            if (!workspace.binding().equals(local.workspace().binding()) || !clientId.equals(local.clientId())) throw changed();
            var properties = local.profile().properties();
            String id = properties.get("collaboration.grant.id");
            String revision = properties.get("collaboration.grant.revision");
            String device = properties.get("collaboration.grant.device");
            if (id == null || revision == null || device == null || !linked.resourceId().equals(properties.get("collaboration.grant.resource"))
                    || !linked.ownerId().equals(properties.get("collaboration.grant.owner")) || !environment.equals(properties.get("collaboration.grant.environment"))) {
                throw new IllegalStateException("Approve Server Sharing To Restore Its Hosting Permission");
            }
            return nativeRequest(workspace, "hosting", new Hosting(id, revision, environment), Device.class).thenCompose(host -> {
                if (!id.equals(host.grantId().toString()) || !revision.equals(host.grantRevision()) || !device.equals(host.deviceId().toString())
                        || !linked.resourceId().equals(host.resourceId()) || !linked.ownerId().equals(host.ownerId().toString())) throw changed();
                check();
                return cloud.server(linked.resourceId());
            });
        }));
    }

    Async<Server> prepare(ServerCollaborationClient cloud, String subject, String name) {
        return exact(original.association()).thenCompose(workspace -> nativeRequest(workspace, "status", new Environment(environment), Status.class).thenCompose(status -> {
            if (!"READY".equals(status.kind())) return Async.completed(status);
            return nativeRequest(workspace, "open", new Environment(environment), Snapshot.class)
                    .thenApply(snapshot -> new Status(status.kind(), snapshot, status.detail()));
        }))
                .thenCompose(status -> {
                    if ("READY".equals(status.kind())) requireOwner(status.snapshot(), subject);
                    else if (!"UNPAIRED".equals(status.kind())) throw new IllegalStateException(status.detail());
                    check();
                    return controller.local(original.scope(), clientId).thenCompose(local -> {
                        check();
                        if (!original.equals(local.workspace().binding()) || !clientId.equals(local.clientId())) throw changed();
                        ControllerAssociation association = original.association();
                        return association.state() == ControllerAssociation.State.LINKED ? cloud.server(association.resourceId())
                                : cloud.register(new Registration(association.sourceId(), association.source().name(), name));
                    }).thenCompose(server -> {
                        check();
                        ControllerAssociation source = original.association();
                        if (!subject.equals(server.ownerId()) || !source.sourceId().equals(server.sourceId()) || !source.source().name().equals(server.kind())
                                || source.state() == ControllerAssociation.State.LINKED && !source.resourceId().equals(server.id())) throw changed();
                        ControllerAssociation linked = new ControllerAssociation(ControllerAssociation.State.LINKED, source.source(), source.kind(), server.id(), source.sourceId(), subject);
                        return exact(source).thenCompose(workspace -> grant(workspace, status, linked))
                                .thenCompose(admitted -> link(linked, admitted)).thenApply(ignored -> server);
                    });
                });
    }

    private Async<Admitted> grant(ControllerWorkspace workspace, Status status, ControllerAssociation association) {
        if ("UNPAIRED".equals(status.kind())) return pair(workspace, association);
        Snapshot snapshot = status.snapshot();
        List<Grant> matching = snapshot.grants().stream().filter(candidate -> matches(candidate, association)).toList();
        if (matching.size() > 1) return Async.failed(changed());
        if (matching.size() == 1) return admit(workspace, association, snapshot.device(), matching.getFirst().id(), matching.getFirst().revision());
        Identity device = snapshot.device();
        return api.controllerApprovalDeadline(active).thenCompose(deadline -> {
            GrantPlan plan = new GrantPlan(UUID.randomUUID().toString(), device.deviceId().toString(), device.revision(), association.resourceId(), HOST, null, null, expires(deadline));
            check();
            return api.communityRequest("POST", ACCOUNT + "grants", JSON.toJson(plan), active).thenCompose(body -> {
                GrantReply grant = JSON.fromJson(body, GrantReply.class);
                if (!plan.id().equals(grant.id()) || !association.ownerId().equals(grant.ownerId()) || !plan.deviceId().equals(grant.deviceId())
                        || !plan.resourceId().equals(grant.resourceId()) || !HOST.equals(grant.scope()) || grant.connectionId() != null || grant.bindingId() != null
                        || grant.revokedAt() != null || !"1".equals(grant.revision()) || !Instant.parse(plan.expiresAt()).equals(Instant.parse(grant.expiresAt()))) throw changed();
                return admit(workspace, association, device, grant.id(), grant.revision());
            });
        });
    }

    private Async<Admitted> pair(ControllerWorkspace workspace, ControllerAssociation association) {
        return nativeRequest(workspace, "pairing", new Environment(environment), Pending.class).thenCompose(pending -> {
            Approval old = pending.approval();
            if (old != null && (pending.acknowledged() || !association.ownerId().equals(old.ownerId()) || !association.resourceId().equals(old.resourceId())
                    || !fingerprint.equals(old.fingerprint()) || !hostingOnly(old.scopes()))) throw changed();
            return api.controllerApprovalDeadline(active).thenCompose(deadline -> {
                Scope scope = new Scope(UUID.randomUUID().toString(), HOST, null, null);
                Approval plan = new Approval(association.ownerId(), UUID.randomUUID().toString(), fingerprint, association.resourceId(),
                        List.of(scope), expires(deadline), old == null ? null : old.peerId());
                check();
                return api.communityRequest("POST", ACCOUNT + "pairings", JSON.toJson(plan), active).thenCompose(body -> {
                    Issue issue = JSON.fromJson(body, Issue.class);
                    if (!plan.peerId().equals(issue.peerId()) || !fingerprint.equals(issue.fingerprint()) || !plan.resourceId().equals(issue.resourceId())
                            || !plan.scopes().equals(issue.scopes()) || !plan.expiresAt().equals(issue.expiresAt())
                            || !Objects.equals(plan.replacementPeerId(), issue.replacementPeerId()) || !Instant.parse(issue.pairingExpiresAt()).isAfter(Instant.now())) throw changed();
                    return nativeRequest(workspace, "pair", new Pairing(issue.pairingCode(), plan, environment), Snapshot.class);
                }).thenCompose(snapshot -> {
                    requireOwner(snapshot, association.ownerId());
                    Grant grant = snapshot.grants().stream().filter(value -> scope.grantId().equals(value.id()) && matches(value, association)).findFirst().orElseThrow(AndroidSshSharing::changed);
                    return admit(workspace, association, snapshot.device(), grant.id(), grant.revision());
                });
            });
        });
    }

    private Async<Admitted> admit(ControllerWorkspace workspace, ControllerAssociation linked, Identity device, String grant, String revision) {
        return nativeRequest(workspace, "admit", new Admission(UUID.fromString(grant), revision, device.deviceId(), linked, environment), Admitted.class).thenApply(value -> {
            Device hosting = value.hostingGrant();
            if (!workspace.binding().equals(value.association().expected()) || !linked.equals(value.association().association())
                    || !device.deviceId().equals(hosting.deviceId()) || !device.revision().equals(hosting.deviceRevision()) || !device.ownerId().equals(hosting.ownerId())
                    || !grant.equals(hosting.grantId().toString()) || !revision.equals(hosting.grantRevision()) || !linked.resourceId().equals(hosting.resourceId())) throw changed();
            return value;
        });
    }

    private Async<Void> link(ControllerAssociation linked, Admitted admitted) {
        Device grant = admitted.hostingGrant();
        return exact(original.association()).thenCompose(workspace -> {
            if (!workspace.binding().equals(admitted.association().expected())) throw changed();
            if (original.association().equals(linked)) return Async.completed(workspace);
            approved.accept(linked);
            ControllerRequest request = request(original, grant, "associate");
            return controller.associate(new ControllerCall<>(request, original, original.revision(), admitted.association()))
                    .exceptionallyCompose(failure -> controller.operation(original.scope(), "registry", request).exceptionallyCompose(missing -> Async.failed(failure)))
                    .thenCompose(operation -> {
                        check();
                        if (!request.id().equals(operation.id()) || !"registry".equals(operation.feature()) || !"associate".equals(operation.kind())) throw changed();
                        if (operation.state() != ControllerOperation.State.SUCCEEDED) throw new IllegalStateException(operation.detail());
                        return exact(linked).thenApply(associated -> {
                            if (!associated.scope().equals(operation.scope())) throw changed();
                            return associated;
                        });
                    }).thenApply(associated -> { committed.accept(associated); return associated; });
        }).thenCompose(workspace -> controller.local(workspace.scope(), clientId).thenCompose(local -> {
            check();
            if (!workspace.binding().equals(local.workspace().binding()) || !clientId.equals(local.clientId())) throw changed();
            var profile = local.profile();
            var properties = new LinkedHashMap<>(profile.properties());
            properties.put("collaboration.grant.id", grant.grantId().toString());
            properties.put("collaboration.grant.revision", grant.grantRevision());
            properties.put("collaboration.grant.owner", grant.ownerId().toString());
            properties.put("collaboration.grant.device", grant.deviceId().toString());
            properties.put("collaboration.grant.resource", grant.resourceId());
            properties.put("collaboration.grant.environment", environment);
            if (properties.equals(profile.properties())) return Async.completed(null);
            ControllerBinding selected = workspace.binding();
            ControllerProfile next = new ControllerProfile(profile.profileId(), profile.parentRevision(), profile.instanceId(), "", properties);
            return controller.profile(new ControllerCall<>(request(selected, grant, "profile"), selected, selected.revision(), next)).thenApply(saved -> {
                check();
                if (!selected.sameOwner(saved)) throw changed();
                return null;
            });
        })).thenCompose(ignored -> exact(linked)).thenApply(saved -> { committed.accept(saved); return null; });
    }

    private Async<ControllerWorkspace> exact(ControllerAssociation association) {
        check();
        return controller.workspaces().thenApply(rows -> {
            check();
            ControllerBinding expected = new ControllerBinding(original.scope(), original.kind(), original.profileId(), original.instanceId(), original.revision(), association);
            return Arrays.stream(rows).filter(row -> expected.sameOwner(row.binding()) && !row.removing()).findFirst().orElseThrow(AndroidSshSharing::changed);
        });
    }

    private <T> Async<T> nativeRequest(ControllerWorkspace workspace, String path, Object input, Class<T> result) {
        check();
        ControllerFeature device = workspace.features().stream().filter(feature -> "device".equals(feature.id())
                && feature.owner() == ControllerOwner.SERVICE && feature.ready() == ControllerReady.READY).findFirst().orElseThrow(AndroidSshSharing::changed);
        var call = new ControllerCall<>(new ControllerRequest(workspace.scope().requestNamespace(), UUID.randomUUID().toString()), workspace.binding(), device.revision(), input);
        return transport.post(DEVICE + path, call, result).thenApply(value -> { check(); return value; });
    }

    private void check() { if (!active.getAsBoolean()) throw new Async.Cancellation(); }

    private static void requireOwner(Snapshot snapshot, String subject) {
        if (snapshot == null || !subject.equals(snapshot.device().ownerId().toString())) throw new SecurityException("The Controller Belongs To Another Account");
    }

    private static boolean hostingOnly(List<Scope> scopes) {
        return scopes.size() == 1 && HOST.equals(scopes.getFirst().scope()) && scopes.getFirst().connectionId() == null && scopes.getFirst().bindingId() == null;
    }

    private static boolean matches(Grant grant, ControllerAssociation linked) {
        return linked.resourceId().equals(grant.resourceId()) && HOST.equals(grant.scope()) && grant.connectionId() == null
                && grant.bindingId() == null && Instant.parse(grant.expiresAt()).isAfter(Instant.now());
    }

    private static String expires(Instant deadline) { return deadline.truncatedTo(ChronoUnit.MILLIS).toString(); }

    private static ControllerRequest request(ControllerBinding binding, Device grant, String phase) {
        String identity = binding.scope().workspaceId() + ":" + binding.revision() + ":" + grant.grantId() + ":" + grant.grantRevision() + ":" + phase;
        return new ControllerRequest(binding.scope().requestNamespace(), UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString());
    }

    private static SecurityException changed() { return new SecurityException("The SSH Controller Or Its Hosting Permission Changed"); }
}
