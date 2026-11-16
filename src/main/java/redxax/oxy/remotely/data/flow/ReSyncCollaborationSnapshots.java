package redxax.oxy.remotely.data.flow;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rebase.collaboration.CollaborationService.Identity;
import restudio.rebase.collaboration.CollaborationService.Snapshot;
import restudio.rebase.collaboration.CollaborationService.Target;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.util.JsonTreeParser;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol.Author;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol.Reference;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol.Request;
import restudio.resync.flow.workspace.WorkspaceSnapshotProtocol.Response;
import restudio.resync.flow.workspace.WorkspaceTarget;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

final class ReSyncCollaborationSnapshots {
    private final ReSyncFlowClient client;
    private final BiPredicate<WorkspaceTarget, JsonObject> send;
    private final Map<WorkspaceTarget, Room> rooms = new LinkedHashMap<>();
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private volatile Map<WorkspaceTarget, CollaborationService> services = Map.of();
    private volatile int generation = -1;
    private long receivingBytes;
    private long uploadBytes;

    ReSyncCollaborationSnapshots(ReSyncFlowClient client, BiPredicate<WorkspaceTarget, JsonObject> send) {
        this.client = client;
        this.send = send;
    }

    CollaborationService service(String type, String id) {
        WorkspaceTarget target = new WorkspaceTarget(type, id);
        CollaborationService service = generation == client.collaborationGeneration() ? services.get(target) : null;
        if (service == null) synchronized (this) { reset(); service = room(target).service; }
        service.identify(client.collaboration().localIdentity());
        return service;
    }

    synchronized void accept(WorkspaceTarget target, JsonObject encoded, boolean bootstrap) {
        reset();
        if (!available() || !client.workspaceJoined(target)) return;
        Room room = room(target);
        String requestId = FlowJson.string(encoded, "requestId", "");
        Pending request = pending.get(requestId);
        if (request != null && request.room != room) return;
        Response response;
        try {
            response = decodeResponse(encoded, requestId);
        } catch (IllegalArgumentException invalid) {
            if (request != null) {
                pending.remove(requestId);
                request.timeout.cancel();
                request.result.fail(invalid);
            }
            throw invalid;
        }
        if (request != null) pending.remove(requestId);
        if (request == null && (!response.requestId().isBlank() || !response.op().equals("list"))) return;
        if (request == null && !bootstrap && room.lease.isBlank()) return;
        if (request != null) {
            request.timeout.cancel();
            boolean current = request.room == room && request.epoch == room.epoch && request.op.equals(response.op());
            if (!current || !response.ok() || !request.lease.isBlank() && !request.lease.equals(response.generation())) {
                request.result.fail(new IllegalStateException(response.error() == null || response.error().isBlank() ? "Workspace Snapshot Was Rejected" : response.error()));
                if (current && !response.ok() && request.lease.equals(room.lease) && ("Workspace Membership Has Changed".equals(response.error())
                        || "Workspace Snapshot Access Has Ended".equals(response.error()))) room.rejoin();
                return;
            }
        }
        if (response.ok() && !response.generation().isBlank()) {
            if (!room.lease.isBlank() && !room.lease.equals(response.generation()) && !bootstrap) {
                if (request != null) request.result.fail(new IllegalStateException("Workspace Membership Changed"));
                return;
            }
            if (!room.lease.isBlank() && !room.lease.equals(response.generation())) room.clear();
            room.lease = response.generation();
            if (response.op().equals("list") || response.op().equals("hello")) room.references(response.references());
        }
        if (request != null) request.result.complete(response);
        if (bootstrap && response.ok()) room.sendFrame();
    }

    synchronized void clear() {
        List<Pending> retired = List.copyOf(pending.values());
        pending.clear();
        retired.forEach(request -> { request.timeout.cancel(); request.result.fail(new IllegalStateException("The ReSync Connection Changed")); });
        rooms.values().forEach(Room::clear);
        rooms.clear();
        services = Map.of();
        generation = -1;
    }

    synchronized void leave(WorkspaceTarget target) {
        Room room = rooms.remove(target);
        if (room != null) room.clear();
        publishServices();
    }

    synchronized void departed(WorkspaceTarget target, String participant) {
        Room room = rooms.get(target);
        if (room == null || participant == null || participant.isBlank()) return;
        room.service.dropCatalogSnapshots(participant);
        room.loading.keySet().removeIf(key -> key.startsWith(participant + '\u0000'));
    }

    private void reset() {
        int current = client.collaborationGeneration();
        if (generation == current) return;
        clear();
        generation = current;
    }

    private boolean available() { return client.isConnectedState() && client.supportsFlowCapability(WorkspaceSnapshotProtocol.CAPABILITY); }

    private Room room(WorkspaceTarget target) {
        Room room = rooms.get(target);
        if (room != null) return room;
        if (rooms.size() >= 32) throw new IllegalStateException("Too Many Shared Workspaces");
        room = new Room(target);
        rooms.put(target, room);
        publishServices();
        return room;
    }

    private void publishServices() {
        Map<WorkspaceTarget, CollaborationService> next = new LinkedHashMap<>();
        rooms.forEach((target, room) -> next.put(target, room.service));
        services = Map.copyOf(next);
    }

    private Async<Response> exchange(Room room, String op, Reference reference, int index, String data) {
        synchronized (this) {
            if (!available() || generation != client.collaborationGeneration() || rooms.get(room.target) != room || !client.workspaceJoined(room.target)) return Async.failed(new IllegalStateException("The ReSync Connection Changed"));
            if (pending.size() >= 32) return Async.failed(new IllegalStateException("Workspace Snapshot Requests Are Full"));
            String id = UUID.randomUUID().toString();
            Request request = new Request(op, id, room.lease, reference == null ? "" : reference.ownerSessionId(), room.target.resourceType(), room.target.resourceId(),
                reference == null ? "workspace" : reference.viewId(), reference == null ? "" : reference.id(), index,
                reference == null ? 0 : reference.total(), reference == null ? 0 : reference.bytes(), data);
            Async<Response> result = Async.pending();
            long epoch = room.epoch;
            result.whenComplete((ignored, failure) -> {
                if (failure == null || failure instanceof Async.Cancellation) return;
                synchronized (ReSyncCollaborationSnapshots.this) {
                    if (room.epoch != epoch || rooms.get(room.target) != room || !room.failures.add(op)) return;
                    ReLog.logger(LogTypes.FLOW).source(LogSource.server(client.getServerId(), client.getServerId()))
                        .component(ReSyncCollaborationSnapshots.class).operation("Workspace Snapshot")
                        .error("Snapshot operation failed: operation=" + op + ",type=" + room.target.resourceType()
                            + ",resource=" + room.target.resourceId(), failure);
                }
            });
            TaskScheduler.ScheduledTask timeout = client.scheduler().schedule(() -> {
                synchronized (ReSyncCollaborationSnapshots.this) {
                    Pending removed = pending.remove(id);
                    if (removed != null) removed.result.fail(new IllegalStateException("Workspace Snapshot Request Timed Out"));
                }
            }, Duration.ofSeconds(30));
            pending.put(id, new Pending(room, room.epoch, room.lease, op, result, timeout));
            JsonObject value = new JsonObject();
            value.add("snapshot", encodeRequest(request));
            if (!send.test(room.target, value)) { pending.remove(id); timeout.cancel(); result.fail(new IllegalStateException("Workspace Snapshot Could Not Be Sent")); }
            result.onCancel(() -> { synchronized (ReSyncCollaborationSnapshots.this) { Pending removed = pending.remove(id); if (removed != null) removed.timeout.cancel(); } });
            return result;
        }
    }

    private static JsonObject encodeRequest(Request request) {
        JsonObject value = new JsonObject();
        value.addProperty("op", request.op());
        value.addProperty("requestId", request.requestId());
        value.addProperty("generation", request.generation());
        value.addProperty("ownerSessionId", request.ownerSessionId());
        value.addProperty("targetType", request.targetType());
        value.addProperty("targetId", request.targetId());
        value.addProperty("viewId", request.viewId());
        value.addProperty("id", request.id());
        value.addProperty("index", request.index());
        value.addProperty("total", request.total());
        value.addProperty("bytes", request.bytes());
        value.addProperty("data", request.data());
        return value;
    }

    private static Response decodeResponse(JsonObject encoded, String requestId) {
        JsonElement version = encoded.get("version");
        boolean numeric = version != null && version.isJsonPrimitive() && version.getAsJsonPrimitive().isNumber();
        if (!numeric || version.getAsDouble() != WorkspaceSnapshotProtocol.VERSION) {
            throw new IllegalArgumentException("Workspace Snapshot Version Is Invalid (Expected " + WorkspaceSnapshotProtocol.VERSION
                + ", Received " + (numeric ? version.getAsDouble() : "Missing Or Invalid") + ")");
        }
        List<Reference> references = new ArrayList<>();
        for (JsonElement value : FlowJson.array(encoded, "references")) {
            if (references.size() >= WorkspaceSnapshotProtocol.MAX_REFERENCES || !value.isJsonObject()) {
                throw new IllegalArgumentException("Workspace Snapshot References Are Invalid");
            }
            references.add(decodeReference(value.getAsJsonObject()));
        }
        JsonObject reference = FlowJson.object(encoded, "reference");
        return new Response(WorkspaceSnapshotProtocol.VERSION, FlowJson.string(encoded, "op", ""), requestId,
            FlowJson.string(encoded, "generation", ""), FlowJson.bool(encoded, "ok", false), FlowJson.string(encoded, "error", ""),
            references, reference == null ? null : decodeReference(reference), FlowJson.integer(encoded, "index", -1), FlowJson.string(encoded, "data", null));
    }

    private static Reference decodeReference(JsonObject value) {
        JsonObject identity = FlowJson.object(value, "author");
        Author author = identity == null ? null : new Author(FlowJson.string(identity, "subjectId", ""), FlowJson.string(identity, "displayName", ""),
            FlowJson.string(identity, "avatar", ""), FlowJson.string(identity, "source", ""));
        return new Reference(FlowJson.string(value, "ownerSessionId", ""), author, FlowJson.string(value, "targetType", ""),
            FlowJson.string(value, "targetId", ""), FlowJson.string(value, "viewId", ""), FlowJson.string(value, "id", ""),
            FlowJson.integer(value, "total", 0), FlowJson.longValue(value, "bytes", -1));
    }

    private final class Room {
        private final WorkspaceTarget target;
        private final CollaborationService service;
        private String lease = "";
        private String owner = "";
        private Async<Void> uploads = Async.completed(null);
        private Async<Void> downloads = Async.completed(null);
        private Async<Response> hello;
        private final Map<String, Reference> loading = new LinkedHashMap<>();
        private final Map<String, Reference> retiring = new LinkedHashMap<>();
        private final Set<String> failures = new HashSet<>();
        private int queued;
        private volatile long epoch;
        private JsonObject frame;
        private long frameVersion;
        private boolean framing;
        private boolean rejoining;

        private Room(WorkspaceTarget target) {
            this.target = target;
            service = new CollaborationService(client.collaboration().localIdentity() == null ? "resync" : client.collaboration().localIdentity().subjectId()) {
                @Override public void pruneCatalogSnapshots(String participant, Target target, Set<String> ids) {
                    List<Snapshot> removed = catalogSnapshots().stream().filter(snapshot -> snapshot.participantId().equals(participant) && snapshot.target().equals(target) && !ids.contains(snapshot.id())).toList();
                    super.pruneCatalogSnapshots(participant, target, ids);
                    long expected = epoch;
                    client.scheduler().execute(() -> {
                        synchronized (ReSyncCollaborationSnapshots.this) {
                            if (expected != epoch || rooms.get(Room.this.target) != Room.this || !participant.equals(owner)) return;
                            for (Snapshot snapshot : removed) {
                                Reference reference = new Reference(participant, null, target.resourceType(), target.resourceId(), target.viewId(), snapshot.id(), 0, snapshot.bytes());
                                retiring.put(snapshot.id(), reference);
                            }
                        }
                    });
                }
            };
            service.identify(client.collaboration().localIdentity());
            service.bind(new CollaborationService.Channel() {
                @Override public boolean available() { return ReSyncCollaborationSnapshots.this.available() && services.get(target) == service && generation == client.collaborationGeneration() && client.workspaceJoined(target); }
                @Override public Async<Void> publishSnapshot(Target selected, String id, String payload) {
                    if (!selected.equals(new Target(target.resourceType(), target.resourceId(), "workspace"))) return Async.failed(new IllegalArgumentException("Workspace Snapshot Target Changed"));
                    synchronized (ReSyncCollaborationSnapshots.this) {
                        if (queued >= 16) return Async.failed(new IllegalStateException("Workspace Snapshot Uploads Are Full"));
                        long bytes = bytes(payload);
                        if (uploadBytes + bytes > WorkspaceSnapshotProtocol.MAX_RETAINED_BYTES) return Async.failed(new IllegalStateException("Workspace Snapshot Upload Memory Is Full"));
                        uploadBytes += bytes;
                        queued++;
                        long admitted = epoch;
                        Async<Void> next = uploads.handle((ignored, failure) -> null).thenCompose(ignored -> admitted == epoch ? upload(id, payload) : Async.failed(new IllegalStateException("Workspace Membership Changed")));
                        uploads = next.whenComplete((ignored, failure) -> { synchronized (ReSyncCollaborationSnapshots.this) { queued--; uploadBytes -= bytes; } });
                        return next;
                    }
                }
                @Override public Async<Void> discardSnapshot(Target selected, String id) {
                    synchronized (ReSyncCollaborationSnapshots.this) {
                        if (!selected.equals(new Target(target.resourceType(), target.resourceId(), "workspace")) || owner.isBlank()) return Async.failed(new IllegalArgumentException("Workspace Snapshot Target Changed"));
                        long expected = epoch;
                        Reference reference = new Reference(owner, null, selected.resourceType(), selected.resourceId(), selected.viewId(), id, 0, 0);
                        return exchange(Room.this, "drop", reference, 0, "").thenAccept(response -> {
                            synchronized (ReSyncCollaborationSnapshots.this) {
                                if (expected != epoch || rooms.get(target) != Room.this) throw new IllegalStateException("Workspace Membership Changed");
                                retiring.remove(id);
                                service.removeCatalogSnapshot(owner, selected, id);
                            }
                        });
                    }
                }
                @Override public void publishPresence(CollaborationService.PresenceUpdate update) {
                    long expected = epoch;
                    client.scheduler().execute(() -> {
                        JsonObject state = JsonTreeParser.parseStrict(update.awareness()).getAsJsonObject();
                        synchronized (ReSyncCollaborationSnapshots.this) { if (expected != epoch) return; frame = state; frameVersion++; sendFrame(); }
                    });
                }
                @Override public void publishMessage(CollaborationService.MessageDraft message) { client.collaboration().publishMessage(message.message()); }
            });
        }

        private Async<Void> upload(String id, String payload) {
            long expected = epoch;
            List<String> chunks = chunks(payload);
            long bytes = bytes(payload);
            Reference reference = new Reference("", null, target.resourceType(), target.resourceId(), "workspace", id, chunks.size(), bytes);
            Async<Response> ready;
            synchronized (ReSyncCollaborationSnapshots.this) {
                ready = ensureLease();
            }
            Async<Response> chain = ready;
            for (int index = 0; index < chunks.size(); index++) {
                int part = index;
                chain = chain.thenCompose(ignored -> expected == epoch ? exchange(this, "put", reference, part, chunks.get(part)) : Async.failed(new IllegalStateException("Workspace Membership Changed")));
            }
            return chain.thenAccept(response -> {
                Reference committed = response.reference();
                if (expected != epoch || !valid(committed) || !committed.id().equals(id) || committed.bytes() != bytes || committed.total() != chunks.size()) throw new IllegalStateException("Workspace Snapshot Receipt Changed");
                owner = committed.ownerSessionId();
                admit(committed, payload);
            });
        }

        private Async<Response> ensureLease() {
            if (!lease.isBlank()) return Async.completed(null);
            if (hello != null) return hello;
            long expected = epoch;
            Async<Response> attempt = exchange(this, "hello", null, 0, "");
            hello = attempt;
            attempt.whenComplete((response, failure) -> {
                synchronized (ReSyncCollaborationSnapshots.this) {
                    if (expected != epoch || hello != attempt) return;
                    hello = null;
                    if (failure == null && !lease.isBlank()) sendFrame();
                }
            });
            return attempt;
        }

        private void references(List<Reference> references) {
            if (references.size() > WorkspaceSnapshotProtocol.MAX_REFERENCES) throw new IllegalArgumentException("Too Many Workspace Snapshots");
            Set<String> present = references.stream().filter(this::valid).map(reference -> reference.ownerSessionId() + '\u0000' + reference.id()).collect(Collectors.toSet());
            service.replaceCatalogSnapshots(service.catalogSnapshots().stream().filter(snapshot -> present.contains(snapshot.participantId() + '\u0000' + snapshot.id())).toList());
            loading.keySet().retainAll(present);
            for (Reference reference : references) {
                if (!valid(reference)) continue;
                if (reference.ownerSessionId().equals(owner) && retiring.containsKey(reference.id())) continue;
                String key = reference.ownerSessionId() + '\u0000' + reference.id();
                if (service.catalogSnapshots().stream().anyMatch(snapshot -> snapshot.participantId().equals(reference.ownerSessionId()) && snapshot.id().equals(reference.id())) || loading.putIfAbsent(key, reference) != null) continue;
                downloads = downloads.handle((ignored, failure) -> null).thenCompose(ignored -> download(reference, key));
            }
        }

        private void sendFrame() {
            if (framing || rejoining || frame == null || rooms.get(target) != this) return;
            if (lease.isBlank()) {
                ensureLease();
                return;
            }
            framing = true;
            long expected = epoch;
            long version = frameVersion;
            String payload = JsonTreeParser.write(frame);
            Reference scope = new Reference("", null, target.resourceType(), target.resourceId(), "workspace", "frame", 0, 0);
            exchange(this, "frame", scope, 0, payload).whenComplete((ignored, failure) -> {
                synchronized (ReSyncCollaborationSnapshots.this) {
                    if (expected != epoch || rooms.get(target) != this) return;
                    framing = false;
                    if (failure != null) return;
                    if (version != frameVersion) { sendFrame(); return; }
                    for (Reference reference : List.copyOf(retiring.values())) {
                        exchange(this, "drop", reference, 0, "").whenComplete((removed, problem) -> {
                            synchronized (ReSyncCollaborationSnapshots.this) { if (problem == null && expected == epoch) retiring.remove(reference.id(), reference); }
                        });
                    }
                }
            });
        }

        private void rejoin() {
            if (rejoining) return;
            clear();
            rejoining = true;
            long expected = epoch;
            try {
                client.scheduler().schedule(() -> {
                    synchronized (ReSyncCollaborationSnapshots.this) {
                        if (expected != epoch || rooms.get(target) != this) return;
                        rejoining = false;
                    }
                    if (client.isCatalogReady() && client.workspaceJoined(target)) {
                        client.resyncWorkspace(target.resourceType(), target.resourceId());
                    }
                }, Duration.ofSeconds(1));
            } catch (IllegalStateException unavailable) {
                rejoining = false;
            }
        }

        private boolean valid(Reference reference) {
            return reference != null && target.resourceType().equals(reference.targetType()) && target.resourceId().equals(reference.targetId())
                && "workspace".equals(reference.viewId()) && reference.ownerSessionId() != null && !reference.ownerSessionId().isBlank()
                && reference.total() > 0 && reference.total() <= WorkspaceSnapshotProtocol.MAX_CHUNKS
                && reference.bytes() >= 0 && reference.bytes() <= WorkspaceSnapshotProtocol.MAX_PAYLOAD_BYTES;
        }

        private Async<Void> download(Reference reference, String key) {
                if (loading.get(key) != reference || rooms.get(target) != this) return Async.failed(new IllegalStateException("Workspace Snapshot Changed"));
                long expected = epoch;
                long stored = rooms.values().stream().flatMap(room -> room.service.catalogSnapshots().stream()).mapToLong(Snapshot::bytes).sum();
                if (stored + receivingBytes + reference.bytes() > WorkspaceSnapshotProtocol.MAX_RETAINED_BYTES) { loading.remove(key); return Async.failed(new IllegalStateException("Workspace Snapshot Memory Is Full")); }
                receivingBytes += reference.bytes();
                StringBuilder payload = new StringBuilder();
                Async<Void> chain = Async.completed(null);
                for (int index = 0; index < reference.total(); index++) {
                    int part = index;
                    chain = chain.thenCompose(ignored -> expected != epoch ? Async.failed(new IllegalStateException("Workspace Membership Changed")) : exchange(this, "get", reference, part, "").thenAccept(response -> {
                        if (!reference.equals(response.reference()) || response.index() != part || response.data() == null || response.data().getBytes(StandardCharsets.UTF_8).length > WorkspaceSnapshotProtocol.MAX_CHUNK_BYTES) throw new IllegalStateException("Workspace Snapshot Chunk Changed");
                        if ((long) payload.length() + response.data().length() > reference.bytes()) throw new IllegalStateException("Workspace Snapshot Is Too Large");
                        payload.append(response.data());
                    }));
                }
                return chain.whenComplete((ignored, failure) -> {
                    synchronized (ReSyncCollaborationSnapshots.this) {
                        receivingBytes -= reference.bytes();
                        if (loading.remove(key) != reference || rooms.get(target) != this || expected != epoch) return;
                        if (failure == null) admit(reference, payload.toString());
                    }
                });
        }

        private void admit(Reference reference, String payload) {
            Snapshot snapshot = snapshot(reference, payload);
            long stored = rooms.values().stream().flatMap(room -> room.service.catalogSnapshots().stream()).mapToLong(Snapshot::bytes).sum();
            if (stored + receivingBytes + snapshot.bytes() > WorkspaceSnapshotProtocol.MAX_RETAINED_BYTES) throw new IllegalStateException("Workspace Snapshot Memory Is Full");
            service.acceptCatalogSnapshot(snapshot);
        }

        private void clear() {
            epoch++;
            lease = "";
            hello = null;
            owner = "";
            loading.clear();
            retiring.clear();
            failures.clear();
            frame = null;
            framing = false;
            rejoining = false;
            List<Pending> retired = pending.values().stream().filter(value -> value.room == this).toList();
            pending.entrySet().removeIf(entry -> entry.getValue().room == this);
            retired.forEach(value -> { value.timeout.cancel(); value.result.fail(new IllegalStateException("Workspace Membership Changed")); });
            service.connectionLost();
        }
    }

    private static Snapshot snapshot(Reference reference, String payload) {
        WorkspaceSnapshotProtocol.Author author = Objects.requireNonNull(reference.author());
        Snapshot snapshot = new Snapshot(reference.ownerSessionId(), new Identity(author.subjectId(), author.displayName(), author.avatar(), author.source()),
            new Target(reference.targetType(), reference.targetId(), reference.viewId()), reference.id(), payload);
        if (snapshot.bytes() != reference.bytes()) throw new IllegalStateException("Workspace Snapshot Size Changed");
        return snapshot;
    }

    private static List<String> chunks(String payload) {
        List<String> chunks = new ArrayList<>();
        int start = 0;
        int bytes = 0;
        for (int index = 0; index < payload.length();) {
            int point = payload.codePointAt(index);
            int size = point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
            if (bytes + size > WorkspaceSnapshotProtocol.MAX_CHUNK_BYTES) { chunks.add(payload.substring(start, index)); start = index; bytes = 0; }
            bytes += size;
            index += Character.charCount(point);
        }
        chunks.add(payload.substring(start));
        return List.copyOf(chunks);
    }

    private static long bytes(String payload) {
        long bytes = 0;
        for (int index = 0; index < payload.length();) {
            int point = payload.codePointAt(index);
            bytes += point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
            index += Character.charCount(point);
        }
        return bytes;
    }

    private record Pending(Room room, long epoch, String lease, String op, Async<Response> result, TaskScheduler.ScheduledTask timeout) { }
}
