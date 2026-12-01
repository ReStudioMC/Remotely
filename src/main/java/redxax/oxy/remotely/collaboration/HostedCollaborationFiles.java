package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CapabilityCollaborationExecution;

import restudio.rebase.collaboration.CollaborationWire;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.collaboration.CapabilityCollaborationExecution.Chunk;
import restudio.rebase.collaboration.CapabilityCollaborationExecution.FileAccess;
import restudio.rebase.collaboration.CapabilityCollaborationExecution.Resolved;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RemoteFileSystemProvider.FileEntry;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.JsonTreeParser;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class HostedCollaborationFiles implements FileAccess {
    private static final int MAX_CHUNK_BYTES = CapabilityCollaborationExecution.MAX_CHUNK_BYTES;
    private static final long MAX_OFFSET = 1L << 40;
    private final String root;
    private final Transport transport;

    public HostedCollaborationFiles(String serverId, Transport transport) {
        if (serverId == null || !serverId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("Hosted Server Identity Is Invalid");
        }
        root = "/files/servers/" + URLEncoder.encode(serverId, StandardCharsets.UTF_8);
        this.transport = Objects.requireNonNull(transport, "Hosted File Transport Is Required");
    }

    @FunctionalInterface
    public interface Transport {
        Async<String> request(String method, String path, String body);
    }

    @Override
    public boolean noFollowListings() {
        return true;
    }

    @Override
    public boolean validatesResolutionAnchors() {
        return true;
    }

    @Override
    public Async<Resolved> resolve(String semantic, boolean allowMissing) {
        return Async.failed(new UnsupportedOperationException("Current Execution Admission Is Required"));
    }

    @Override
    public Async<Resolved> resolve(String semantic, boolean allowMissing, Runnable fence) {
        try {
            JsonObject body = path(CollaborationWire.normalizePath(semantic));
            body.addProperty("allowMissing", allowMissing);
            return execute("resolve", body, fence).thenApply(result -> {
                String canonical = canonical(result);
                boolean exists = CollaborationWire.bool(result, "exists");
                boolean directory = CollaborationWire.bool(result, "directory");
                if (!exists && (!allowMissing || directory)) throw new IllegalStateException("Hosted File Resolution Is Invalid");
                return new Resolved(RemotePath.of(canonical), canonical, identity(result));
            });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<Chunk> read(Resolved resolved, long offset, int maxBytes, Runnable fence) {
        try {
            offset(offset);
            if (maxBytes < 1 || maxBytes > MAX_CHUNK_BYTES) throw new IllegalArgumentException("File Read Limit Is Invalid");
            JsonObject body = resolved(resolved);
            body.addProperty("offset", Long.toString(offset));
            body.addProperty("maxBytes", maxBytes);
            return execute("read", body, fence).thenApply(result -> {
                fence.run();
                if (exact(result, "offset") != offset || !identity(result).equals(resolved.identity())) {
                    throw new IllegalStateException("Hosted File Identity Or Offset Changed");
                }
                String encoded = CollaborationWire.string(result, "content");
                if (encoded.length() > 4 * ((maxBytes + 2) / 3)) throw new IllegalStateException("Hosted File Chunk Exceeds Its Limit");
                byte[] bytes = Base64.getDecoder().decode(encoded);
                boolean last = CollaborationWire.bool(result, "finalChunk");
                if (bytes.length > maxBytes || bytes.length == 0 && !last) throw new IllegalStateException("Hosted File Chunk Is Invalid");
                return new Chunk(bytes, last);
            });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<String> write(Resolved resolved, long offset, byte[] content, boolean finalChunk, boolean create, Runnable fence) {
        try {
            offset(offset);
            byte[] bytes = Objects.requireNonNull(content, "File Content Is Required").clone();
            if (bytes.length > MAX_CHUNK_BYTES || offset > MAX_OFFSET - bytes.length) throw new IllegalArgumentException("File Chunk Is Too Large");
            JsonObject body = resolved(resolved);
            body.addProperty("offset", Long.toString(offset));
            body.addProperty("content", Base64.getEncoder().encodeToString(bytes));
            body.addProperty("finalChunk", finalChunk);
            body.addProperty("create", create);
            return execute("write", body, fence).thenApply(result -> {
                fence.run();
                if (exact(result, "offset") != offset + bytes.length) throw new IllegalStateException("Hosted File Write Offset Changed");
                return identity(result);
            });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<String> createDirectory(Resolved resolved, Runnable fence) {
        try {
            canonical(resolved);
            return execute("directory", path(resolved.semantic()), fence).thenApply(result -> {
                fence.run();
                if (!canonical(result).equals(resolved.semantic())) throw new IllegalStateException("Hosted Folder Path Changed");
                return identity(result);
            });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public CapabilityDescriptor availability(String action) {
        return action != null && action.startsWith("file.") ? CapabilityDescriptor.supported(action)
                : CapabilityDescriptor.unavailable(action, "Hosted File Action Is Unavailable");
    }

    @Override
    public Async<List<FileEntry>> list(Resolved resolved, Runnable fence) {
        try {
            return execute("list", resolved(resolved), fence).thenApply(result -> {
                JsonElement value = CollaborationWire.required(result, "entries");
                if (!value.isJsonArray() || value.getAsJsonArray().size() > 10000) throw new IllegalStateException("Hosted File Listing Is Too Large");
                List<FileEntry> entries = new ArrayList<>();
                for (JsonElement item : value.getAsJsonArray()) {
                    JsonObject entry = CollaborationWire.object(item);
                    String canonical = canonical(entry);
                    RemotePath target = RemotePath.of(canonical);
                    String name = CollaborationWire.string(entry, "name");
                    String size = CollaborationWire.string(entry, "size");
                    String modified = CollaborationWire.string(entry, "modified");
                    if (!target.parent().equals(resolved.path()) || !target.fileName().equals(name)
                            || name.isEmpty() || !size.matches("0|[1-9][0-9]{0,19}") || modified.length() > 128) {
                        throw new IllegalStateException("Hosted File Listing Is Invalid");
                    }
                    entries.add(new FileEntry(target, CollaborationWire.bool(entry, "directory"), size, modified, name));
                }
                return List.copyOf(entries);
            });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<Boolean> isDirectory(Resolved resolved, Runnable fence) {
        try {
            JsonObject body = path(resolved.semantic());
            body.addProperty("allowMissing", false);
            return execute("resolve", body, fence).thenApply(result -> {
                if (!canonical(result).equals(resolved.semantic()) || !identity(result).equals(resolved.identity())
                        || !CollaborationWire.bool(result, "exists")) throw new IllegalStateException("Hosted File Identity Changed");
                return CollaborationWire.bool(result, "directory");
            });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<Void> delete(Resolved resolved, Runnable fence) {
        try {
            return execute("delete", resolved(resolved), fence).thenApply(result -> null);
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<Void> move(Resolved source, Resolved destination, Runnable fence) {
        try {
            JsonObject body = resolved(source);
            canonical(destination);
            body.addProperty("destination", destination.semantic());
            body.addProperty("destinationIdentity", validIdentity(destination.identity()));
            return execute("move", body, fence).thenApply(result -> null);
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<Void> revoke(ExecutionAdmission.Stamp stamp) {
        try {
            JsonObject body = new JsonObject();
            body.addProperty("authorityId", stamp.authorityId());
            body.addProperty("expiresAt", stamp.expiresAt());
            return post(root + "/admission/revoke", body).thenApply(result -> {
                revoked(result);
                return null;
            });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    private Async<JsonObject> execute(String kind, JsonObject arguments, Runnable fence) {
        ExecutionAdmission admission = ExecutionAdmission.require(fence);
        String operation = UUID.randomUUID().toString();
        String endpoint = root + "/admission/" + operation;
        JsonObject stamp = stamp(admission.stamp());
        JsonObject abort = new JsonObject();
        abort.add("admission", stamp.deepCopy());
        ExecutionAdmission.Registration registration = admission.register(operation,
                () -> post(endpoint + "/abort", abort).thenApply(result -> { revoked(result); return null; }));
        Async<JsonObject> output = Async.pending();
        Runnable cancel = () -> abort(endpoint, abort, registration, output, new Async.Cancellation());
        output.onCancel(cancel);
        try {
            JsonObject body = new JsonObject();
            body.add("admission", stamp);
            body.addProperty("kind", kind);
            body.add("arguments", arguments.deepCopy());
            JsonArray anchors = new JsonArray();
            for (ExecutionAdmission.Anchor anchor : admission.anchors()) {
                JsonObject value = path(anchor.path());
                value.addProperty("canonical", anchor.canonical());
                value.addProperty("identity", anchor.identity());
                anchors.add(value);
            }
            body.add("anchors", anchors);
            admission.check();
            post(endpoint + "/prepare", body).whenComplete((ready, failure) -> {
                if (failure != null) { abort(endpoint, abort, registration, output, failure); return; }
                try {
                    if (output.isDone()) { cancel.run(); return; }
                    if (!operation.equals(CollaborationWire.string(ready, "operationId"))
                            || !"READY".equals(CollaborationWire.string(ready, "state"))) throw new IllegalStateException("Hosted File Preparation Is Invalid");
                    String expiry = CollaborationWire.string(ready, "expiresAt");
                    if (Instant.parse(expiry).isAfter(Instant.parse(admission.stamp().expiresAt()))) {
                        throw new IllegalStateException("Hosted File Preparation Exceeds Its Lease");
                    }
                    String challenge = validIdentity(CollaborationWire.string(ready, "challenge"));
                    String prefix = switch (kind) {
                        case "resolve" -> CollaborationWire.bool(arguments, "allowMissing") ? "resolve-write" : "resolve-read";
                        case "write" -> CollaborationWire.bool(arguments, "create") ? "write-create" : "write-update";
                        default -> kind;
                    };
                    if (!challenge.matches(prefix + ":[0-9a-f]{12}4[0-9a-f]{3}[89ab][0-9a-f]{15}")) {
                        throw new IllegalStateException("Hosted File Challenge Does Not Match Its Operation");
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
                                    || !"SUCCEEDED".equals(CollaborationWire.string(receipt, "state"))) {
                                throw new IllegalStateException("Hosted File Receipt Is Invalid");
                            }
                            JsonObject result = CollaborationWire.object(CollaborationWire.required(receipt, "result"));
                            registration.complete();
                            admission.check();
                            output.complete(result);
                        } catch (Throwable invalid) { abort(endpoint, abort, registration, output, invalid); }
                    });
                } catch (Throwable invalid) { abort(endpoint, abort, registration, output, invalid); }
            });
        } catch (Throwable failure) { abort(endpoint, abort, registration, output, failure); }
        return output;
    }

    private void abort(String endpoint, JsonObject body, ExecutionAdmission.Registration registration,
                       Async<JsonObject> output, Throwable original) {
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
        if (encoded.getBytes(StandardCharsets.UTF_8).length > 131072) throw new IllegalArgumentException("Hosted File Request Exceeds Its Limit");
        return transport.request("POST", endpoint, encoded).thenApply(json -> {
            if (json == null || json.length() > 4194304 || json.getBytes(StandardCharsets.UTF_8).length > 4194304) {
                throw new IllegalStateException("Hosted File Response Exceeds Its Limit");
            }
            return CollaborationWire.object(JsonTreeParser.parse(json));
        });
    }

    private static void revoked(JsonObject result) {
        if (!"REVOKED".equals(CollaborationWire.string(result, "state"))) throw new IllegalStateException("Hosted File Revocation Is Unconfirmed");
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

    private static JsonObject resolved(Resolved value) {
        canonical(value);
        JsonObject body = path(value.semantic());
        body.addProperty("identity", validIdentity(value.identity()));
        return body;
    }

    private static void canonical(Resolved value) {
        Objects.requireNonNull(value, "Resolved File Is Required");
        if (!value.path().value().equals(value.semantic())) throw new IllegalArgumentException("Hosted File Path Is Invalid");
    }

    private static JsonObject path(String path) {
        JsonObject body = new JsonObject();
        body.addProperty("path", path);
        return body;
    }

    private static String canonical(JsonObject result) {
        String path = CollaborationWire.string(result, "path");
        if (!CollaborationWire.normalizePath(path).equals(path)) throw new IllegalStateException("Hosted File Path Is Not Canonical");
        return path;
    }

    private static String identity(JsonObject result) {
        return validIdentity(CollaborationWire.string(result, "identity"));
    }

    private static String validIdentity(String identity) {
        if (identity == null || identity.isBlank() || identity.length() > 4096 || identity.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IllegalArgumentException("Hosted File Identity Is Invalid");
        }
        return identity;
    }

    private static long exact(JsonObject result, String name) {
        String value = CollaborationWire.string(result, name);
        if (!value.matches("0|[1-9][0-9]{0,12}")) throw new IllegalArgumentException("File Offset Is Invalid");
        long offset = Long.parseLong(value);
        offset(offset);
        return offset;
    }

    private static void offset(long offset) {
        if (offset < 0 || offset > MAX_OFFSET) throw new IllegalArgumentException("File Offset Is Invalid");
    }
}
