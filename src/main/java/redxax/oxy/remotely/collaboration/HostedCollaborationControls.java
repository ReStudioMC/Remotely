package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CapabilityCollaborationExecution;

import restudio.rebase.collaboration.CollaborationWire;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import restudio.rebase.collaboration.CapabilityCollaborationExecution.ControlAccess;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.JsonTreeParser;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class HostedCollaborationControls implements ControlAccess {
    private static final Set<String> ACTIONS = Set.of("terminal.sendCommand", "server.start", "server.stop", "server.restart", "server.kill");
    private final String root;
    private final Transport transport;

    @FunctionalInterface
    public interface Transport {
        Async<String> request(String method, String path, String body);
    }

    public HostedCollaborationControls(String serverId, Transport transport) {
        if (serverId == null || !serverId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("Hosted Server Identity Is Invalid");
        }
        root = "/controls/servers/" + URLEncoder.encode(serverId, StandardCharsets.UTF_8);
        this.transport = Objects.requireNonNull(transport, "Hosted Control Transport Is Required");
    }

    @Override
    public CapabilityDescriptor availability(String action) {
        return ACTIONS.contains(action) ? CapabilityDescriptor.supported(action)
                : CapabilityDescriptor.unavailable(action, "Server Control Is Unavailable");
    }

    @Override
    public Async<Void> command(String command, ExecutionAdmission admission) {
        if (command == null || command.isBlank() || command.getBytes(StandardCharsets.UTF_8).length > 8192
                || command.codePoints().anyMatch(Character::isISOControl)) {
            return Async.failed(new IllegalArgumentException("Server Command Is Invalid"));
        }
        JsonObject arguments = new JsonObject();
        arguments.addProperty("command", command);
        return execute("command", arguments, admission);
    }

    @Override
    public Async<Void> power(String signal, ExecutionAdmission admission) {
        if (signal == null || !Set.of("start", "stop", "restart", "kill").contains(signal)) {
            return Async.failed(new IllegalArgumentException("Server Power Action Is Invalid"));
        }
        return execute(signal, new JsonObject(), admission);
    }

    @Override
    public Async<Void> revoke(ExecutionAdmission.Stamp stamp) {
        try {
            JsonObject body = new JsonObject();
            body.addProperty("authorityId", stamp.authorityId());
            body.addProperty("expiresAt", stamp.expiresAt());
            return post(root + "/admission/revoke", body).thenApply(result -> { revoked(result); return null; });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    private Async<Void> execute(String kind, JsonObject arguments, ExecutionAdmission admission) {
        try {
            Objects.requireNonNull(admission, "Execution Admission Is Required");
            String operation = UUID.randomUUID().toString();
            String endpoint = root + "/admission/" + operation;
            JsonObject stamp = stamp(admission.stamp());
            JsonObject abort = new JsonObject();
            abort.add("admission", stamp.deepCopy());
            ExecutionAdmission.Registration registration = admission.register(operation,
                    () -> post(endpoint + "/abort", abort).thenApply(result -> { revoked(result); return null; }));
            Async<Void> output = Async.pending();
            Runnable cancel = () -> abort(endpoint, abort, registration, output, new Async.Cancellation());
            output.onCancel(cancel);
            try {
                admission.check();
                JsonObject body = new JsonObject();
                body.add("admission", stamp);
                body.addProperty("kind", kind);
                body.add("arguments", arguments.deepCopy());
                JsonArray anchors = new JsonArray();
                for (ExecutionAdmission.Anchor anchor : admission.anchors()) {
                    JsonObject value = new JsonObject();
                    value.addProperty("path", anchor.path());
                    value.addProperty("canonical", anchor.canonical());
                    value.addProperty("identity", anchor.identity());
                    anchors.add(value);
                }
                body.add("anchors", anchors);
                post(endpoint + "/prepare", body).whenComplete((ready, failure) -> {
                    if (failure != null) { abort(endpoint, abort, registration, output, failure); return; }
                    try {
                        if (output.isDone()) { cancel.run(); return; }
                        if (!operation.equals(CollaborationWire.string(ready, "operationId"))
                                || !"READY".equals(CollaborationWire.string(ready, "state"))) {
                            throw new IllegalStateException("Hosted Control Preparation Is Invalid");
                        }
                        Instant expiry = Instant.parse(CollaborationWire.string(ready, "expiresAt"));
                        if (expiry.isAfter(Instant.parse(admission.stamp().expiresAt()))) {
                            throw new IllegalStateException("Hosted Control Preparation Exceeds Its Lease");
                        }
                        String challenge = CollaborationWire.string(ready, "challenge");
                        if (!challenge.matches(kind + ":[0-9a-f]{12}4[0-9a-f]{3}[89ab][0-9a-f]{15}")) {
                            throw new IllegalStateException("Hosted Control Challenge Is Invalid");
                        }
                        JsonObject commit = new JsonObject();
                        commit.addProperty("authorityId", admission.stamp().authorityId());
                        commit.addProperty("challenge", challenge);
                        Async<JsonObject> committed;
                        try (ExecutionAdmission.Accepted accepted = admission.admit()) {
                            committed = post(endpoint + "/commit", commit);
                        }
                        committed.whenComplete((receipt, commitFailure) -> {
                            if (commitFailure != null) { abort(endpoint, abort, registration, output, commitFailure); return; }
                            try {
                                if (!operation.equals(CollaborationWire.string(receipt, "operationId"))
                                        || !"SUCCEEDED".equals(CollaborationWire.string(receipt, "state"))
                                        || !CollaborationWire.object(CollaborationWire.required(receipt, "result")).entrySet().isEmpty()) {
                                    throw new IllegalStateException("Hosted Control Receipt Is Invalid");
                                }
                                registration.complete();
                                admission.check();
                                output.complete(null);
                            } catch (Throwable invalid) { abort(endpoint, abort, registration, output, invalid); }
                        });
                    } catch (Throwable invalid) { abort(endpoint, abort, registration, output, invalid); }
                });
            } catch (Throwable failure) { abort(endpoint, abort, registration, output, failure); }
            return output;
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    private void abort(String endpoint, JsonObject body, ExecutionAdmission.Registration registration, Async<Void> output, Throwable original) {
        try {
            post(endpoint + "/abort", body).whenComplete((result, failure) -> {
                if (failure == null) {
                    try { revoked(result); registration.complete(); }
                    catch (Throwable invalid) { original.addSuppressed(invalid); }
                } else if (failure != original) original.addSuppressed(failure);
                output.fail(original);
            });
        } catch (Throwable failure) {
            if (failure != original) original.addSuppressed(failure);
            output.fail(original);
        }
    }

    private Async<JsonObject> post(String endpoint, JsonObject body) {
        String encoded = body.toString();
        if (encoded.getBytes(StandardCharsets.UTF_8).length > 131072) throw new IllegalArgumentException("Hosted Control Request Exceeds Its Limit");
        return transport.request("POST", endpoint, encoded).thenApply(json -> {
            if (json == null || json.length() > 4194304 || json.getBytes(StandardCharsets.UTF_8).length > 4194304) {
                throw new IllegalStateException("Hosted Control Response Exceeds Its Limit");
            }
            return CollaborationWire.object(JsonTreeParser.parse(json));
        });
    }

    private static void revoked(JsonObject result) {
        if (!"REVOKED".equals(CollaborationWire.string(result, "state"))) throw new IllegalStateException("Hosted Control Revocation Is Unconfirmed");
    }

    private static JsonObject stamp(ExecutionAdmission.Stamp value) {
        JsonObject result = new JsonObject();
        result.addProperty("authorityId", value.authorityId());
        result.addProperty("principalId", value.principalId());
        result.addProperty("serverId", value.serverId());
        result.addProperty("sessionId", value.sessionId());
        result.addProperty("generation", value.generation());
        result.addProperty("revision", value.revision());
        result.addProperty("requestId", value.requestId());
        result.addProperty("requestIdentity", value.requestIdentity());
        result.addProperty("action", value.action());
        result.addProperty("expiresAt", value.expiresAt());
        return result;
    }
}
