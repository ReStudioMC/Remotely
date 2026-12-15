package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFrameTransport;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncProtocolContract;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Failure;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class CollaborationReSyncTransport implements ReSyncFrameTransport {
    private static final int CHUNK_BYTES = 32768;
    private static final int RECEIVE_BATCH = 8;
    private final BiFunction<String, JsonObject, Async<JsonObject>> requests;
    private final BooleanSupplier active;
    private final TaskScheduler scheduler;
    private final String connection;
    private final int chunkBytes;
    private final int replyBytes;
    private final boolean frameBatch;
    private final boolean sendBatch;
    private final boolean pollCredit;
    private final int sendBytes;
    private final int sendWindow;
    private final ArrayDeque<Pending> sends = new ArrayDeque<>();
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();
    private Predicate<byte[]> frames = ignored -> true;
    private final ArrayDeque<byte[]> retainedFrames = new ArrayDeque<>();
    private Runnable opened = () -> {};
    private Runnable closed = () -> {};
    private Consumer<Throwable> errors = ignored -> {};
    private Consumer<String> reasons = ignored -> {};
    private Runnable sendReady = () -> {};
    private State state = State.NEW;
    private String reason = "";
    private long sendSequence = 1;
    private long receiveSequence = 1;
    private long queuedBytes;
    private boolean sending;
    private boolean drainScheduled;
    private boolean draining;
    private boolean publishing;
    private boolean pollActive;
    private boolean pollScheduled;
    private long retainedBytes;
    private long sendBatchSequence = 1;
    private long plannedSendSequence = 1;
    private final ArrayDeque<Batch> batches = new ArrayDeque<>();
    private Async<JsonObject> sendingRequest;
    private Async<JsonObject> polling;
    private TaskScheduler.ScheduledTask pollTask;
    private Runnable presentationWake;

    CollaborationReSyncTransport(BiFunction<String, JsonObject, Async<JsonObject>> requests, BooleanSupplier active, int maxMessageBytes, TaskScheduler scheduler, String connection, int negotiatedChunkBytes, int negotiatedReplyBytes, boolean frameBatch) {
        this(requests, active, maxMessageBytes, scheduler, connection, negotiatedChunkBytes, negotiatedReplyBytes, frameBatch, false, false, negotiatedChunkBytes, 1);
    }

    private CollaborationReSyncTransport(BiFunction<String, JsonObject, Async<JsonObject>> requests, BooleanSupplier active, int maxMessageBytes, TaskScheduler scheduler, String connection, int negotiatedChunkBytes, int negotiatedReplyBytes, boolean frameBatch, boolean sendBatch, boolean pollCredit, int negotiatedSendBytes, int sendWindow) {
        this.requests = Objects.requireNonNull(requests);
        this.active = Objects.requireNonNull(active);
        this.scheduler = scheduler;
        this.connection = connection;
        chunkBytes = Math.max(1, Math.min(negotiatedChunkBytes, (maxMessageBytes - 2048) / 4 * 3));
        replyBytes = negotiatedReplyBytes;
        this.frameBatch = frameBatch;
        this.sendBatch = sendBatch;
        this.sendWindow = sendBatch ? sendWindow : 1;
        this.pollCredit = pollCredit && frameBatch;
        sendBytes = Math.max(1, Math.min(negotiatedSendBytes, Math.min(chunkBytes, (maxMessageBytes - 8192) / 4 * 3)));
    }

    public static Async<Void> open(CollaborationGuestTarget target, FlowManager flows, TaskScheduler scheduler) {
        return open(target, flows, scheduler, () -> true);
    }

    public static Async<Void> open(CollaborationGuestTarget target, FlowManager flows, TaskScheduler scheduler, BooleanSupplier admission) {
        Async<Void> opening = ensure(target, flows, scheduler).thenCompose(ignored ->
                flows.openConnectedReSyncStudio(target.reSyncConnection(flows), target.view(), () -> target.active() && admission.getAsBoolean()));
        Notification[] notice = {null};
        ScreenManager.getInstance().execute(() -> {
            if (!opening.isDone()) notice[0] = new Notification.Builder().message("Connecting To ReSync").loading(true).autoSlideOut(false).build();
        });
        opening.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (notice[0] == null) return;
            notice[0].setDismissAfterSeconds(0.5f);
            notice[0].update().loading(false).autoSlideOut(true).commit();
        }));
        return opening;
    }

    public static Async<Void> ensure(CollaborationGuestTarget target, FlowManager flows, TaskScheduler scheduler) {
        var capability = target.capabilities().action("resync.open");
        if (!capability.available()) return Async.failed(new IllegalStateException(capability.detail()));
        return target.openReSync(() -> {
            FlowManager.ServerConnectionToken existing = target.reSyncConnection(flows);
            Async<Void> connection = flows.isCurrentServerConnection(existing)
                    ? Async.completed(null) : connect(target, flows, scheduler);
            return connection.thenCompose(ignored -> {
                CollaborationReSyncTransport transport = target.reSyncTransport();
                if (transport == null) return Async.failed(new IllegalStateException("The Shared ReSync Connection Has Ended"));
                return flows.awaitNetworkClient(transport).thenApply(readiness -> {
                    FlowManager.ServerConnectionToken token = target.reSyncConnection(flows);
                    if (readiness != ReSyncFlowClient.ReadinessState.READY || !target.active()
                            || target.reSyncTransport() != transport || token == null || !flows.isCurrentServerConnection(token)) {
                        String reason = transport.closeReason();
                        transport.close();
                        if (readiness == ReSyncFlowClient.ReadinessState.INCOMPATIBLE) {
                            throw new IllegalStateException("Update ReSync And Remotely To Use This Server");
                        }
                        throw new IllegalStateException(reason.isBlank() ? "The Shared ReSync Connection Is Not Ready" : reason);
                    }
                    flows.nameStudioServer(token.serverId(), target.name());
                    CollaborationComposition composition = flows.getClient().collaboration();
                    if (composition != null) composition.bindReSyncTarget(token.source(), target.view());
                    return null;
                });
            });
        });
    }

    private static Async<Void> connect(CollaborationGuestTarget target, FlowManager flows, TaskScheduler scheduler) {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("chunkBytes", CHUNK_BYTES);
        arguments.addProperty("frameReplies", true);
        arguments.addProperty("frameBatch", true);
        arguments.addProperty("sendBatch", true);
        arguments.addProperty("sendWindow", 4);
        arguments.addProperty("pollCredit", true);
        return target.request("resync.open", "/", arguments).thenCompose(result -> {
            CollaborationReSyncTransport transport = new CollaborationReSyncTransport((action, payload) -> target.request(action, "/", payload), target::active, target.maxMessageBytes(), scheduler, CollaborationWire.string(result, "connection"),
                    CollaborationWire.integer(result, "chunkBytes", 8192, 1, CHUNK_BYTES),
                    CollaborationWire.integer(result, "replyBytes", CHUNK_BYTES, 1, ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES),
                    result.has("frameBatch") && CollaborationWire.bool(result, "frameBatch"),
                    result.has("sendBatch") && CollaborationWire.bool(result, "sendBatch"),
                    result.has("pollCredit") && CollaborationWire.bool(result, "pollCredit"),
                    CollaborationWire.integer(result, "sendBytes", CHUNK_BYTES, 1, CHUNK_BYTES),
                    CollaborationWire.integer(result, "sendWindow", 1, 1, 4));
            target.reSync(transport, CollaborationWire.string(result, "serverId"));
            return flows.connectNetworkReSync(CollaborationWire.string(result, "serverId"),
                    CollaborationWire.string(result, "credential"), transport, () -> target.active() && target.reSyncTransport() == transport)
                    .whenComplete((ignored, failure) -> { if (failure != null) transport.close(); });
        });
    }

    @Override public synchronized void setFrameHandler(Consumer<byte[]> handler) { Objects.requireNonNull(handler); frames = frame -> { handler.accept(frame); return true; }; }
    @Override public synchronized void setFrameAdmissionHandler(Predicate<byte[]> handler) { frames = Objects.requireNonNull(handler); }
    @Override public boolean retainsRejectedFrames() { return true; }
    @Override public synchronized void setCloseHandler(Runnable handler) { closed = Objects.requireNonNull(handler); }
    @Override public synchronized void setOpenHandler(Runnable handler) { opened = Objects.requireNonNull(handler); }
    @Override public synchronized void setErrorHandler(Consumer<Throwable> handler) { errors = Objects.requireNonNull(handler); }
    @Override public synchronized void setCloseReasonHandler(Consumer<String> handler) { reasons = Objects.requireNonNull(handler); }
    @Override public synchronized void setSendReadyHandler(Runnable handler) { sendReady = Objects.requireNonNull(handler); }
    @Override public synchronized State state() { return state; }
    @Override public synchronized String closeReason() { return reason; }
    @Override public synchronized boolean isOpen() { return state == State.OPEN && active.getAsBoolean(); }
    @Override public boolean reusableAfterDisconnect() { return false; }
    @Override public Duration responseWaitBudget() { return Duration.ofSeconds(30); }

    @Override public void connect() {
        Runnable callback;
        synchronized (this) {
            if (state != State.NEW) return;
            if (!active.getAsBoolean()) { fail(new IllegalStateException("Collaboration Session Has Ended")); return; }
            state = State.OPEN;
            callback = opened;
        }
        callback.run();
        poll();
    }

    @Override public void send(byte[] frame) {
        if (!trySend(frame)) throw new IllegalStateException("Shared ReSync Send Queue Is Unavailable");
    }

    @Override public boolean trySend(byte[] frame) { return trySend(frame, null); }

    @Override public boolean trySend(byte[] frame, Consumer<SendResult> callback) { return admitSend(frame, callback) == SendAdmission.ACCEPTED; }

    @Override public SendAdmission admitSend(byte[] frame, Consumer<SendResult> callback) {
        synchronized (this) {
            if (!isOpen()) return SendAdmission.CLOSED;
            if (frame == null || frame.length < 12 || frame.length > ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES) return SendAdmission.INVALID;
            if (sends.size() >= 32 || queuedBytes + frame.length > 2L * ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES) return SendAdmission.QUEUE_FULL;
            sends.addLast(new Pending(frame.clone(), callback, sends.size() + 1, queuedBytes + frame.length));
            queuedBytes += frame.length;
        }
        scheduleDrain();
        return SendAdmission.ACCEPTED;
    }

    private void scheduleDrain() {
        synchronized (this) {
            if (drainScheduled || draining || !isOpen() || sends.isEmpty()) return;
            if (sendBatch ? batches.size() >= sendWindow || sends.peekLast().reserved == sends.peekLast().bytes.length : sending) return;
            drainScheduled = true;
        }
        try { scheduler.execute(this::drain); }
        catch (Throwable failure) { fail(failure); }
    }

    private void drain() {
        Pending pending = null;
        boolean claimed = false;
        List<Batch> dispatch = new ArrayList<>();
        try {
            synchronized (this) {
                drainScheduled = false;
                if (draining || !isOpen() || sends.isEmpty()) return;
                draining = true;
                claimed = true;
                if (sendBatch) {
                    while (batches.size() < sendWindow) {
                        Batch batch = batch();
                        if (batch == null) break;
                        batches.addLast(batch);
                        dispatch.add(batch);
                    }
                } else if (!sending) {
                    sending = true;
                    pending = sends.peekFirst();
                }
            }
            for (Batch batch : dispatch) sendBatch(batch, 0);
            if (pending != null) sendPart(pending, pending.offset);
        } catch (Throwable failure) { fail(failure); }
        finally {
            if (claimed) {
                synchronized (this) { draining = false; }
                scheduleDrain();
            }
        }
    }

    private Batch batch() {
        JsonObject arguments = arguments();
        arguments.addProperty("batch", Long.toString(sendBatchSequence));
        JsonArray values = new JsonArray();
        List<Part> parts = new ArrayList<>();
        int remaining = sendBytes;
        long sequence = plannedSendSequence;
        int finalOffset = 0;
        for (Pending pending : sends) {
            if (pending.reserved == pending.bytes.length) continue;
            int end = Math.min(pending.bytes.length, pending.reserved + remaining);
            JsonObject value = new JsonObject();
            value.addProperty("sequence", Long.toString(sequence));
            value.addProperty("offset", pending.reserved);
            value.addProperty("content", Base64.getEncoder().encodeToString(Arrays.copyOfRange(pending.bytes, pending.reserved, end)));
            value.addProperty("last", end == pending.bytes.length);
            values.add(value);
            parts.add(new Part(pending, end));
            remaining -= end - pending.reserved;
            pending.reserved = end;
            finalOffset = end;
            if (end == pending.bytes.length) {
                sequence = Math.incrementExact(sequence);
                finalOffset = 0;
            }
            if (remaining == 0 || end != pending.bytes.length || parts.size() == 32) break;
        }
        if (parts.isEmpty()) return null;
        arguments.add("frames", values);
        Batch batch = new Batch(arguments, parts, sendBatchSequence, sequence, finalOffset);
        sendBatchSequence = Math.incrementExact(sendBatchSequence);
        plannedSendSequence = sequence;
        return batch;
    }

    private void sendBatch(Batch batch, int attempt) {
        synchronized (this) { if (!isOpen() || !batches.contains(batch) || batch.acknowledged) return; }
        Async<JsonObject> request;
        try { request = requests.apply("resync.send", batch.arguments.deepCopy()); }
        catch (Throwable failure) { retryBatch(batch, attempt, failure); return; }
        synchronized (this) {
            if (!isOpen() || !batches.contains(batch)) { request.cancel(); return; }
            batch.request = request;
        }
        request.whenComplete((result, failure) -> {
            synchronized (this) {
                if (batch.request != request || !isOpen() || !batches.contains(batch)) return;
                batch.request = null;
            }
            if (failure != null) { retryBatch(batch, attempt, failure); return; }
            try {
                if (result.size() != 3 || !Long.toString(batch.batch).equals(CollaborationWire.string(result, "batch"))
                        || !Long.toString(batch.sequence).equals(CollaborationWire.string(result, "sequence"))
                        || CollaborationWire.integer(result, "offset", -1, 0, ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES) != batch.offset) {
                    throw new IllegalStateException("Shared ReSync Send Receipt Changed");
                }
                List<Pending> completed = new ArrayList<>();
                Runnable available;
                synchronized (this) {
                    if (!isOpen() || !batches.contains(batch)) return;
                    batch.acknowledged = true;
                    while (!batches.isEmpty() && batches.peekFirst().acknowledged) {
                        Batch admitted = batches.removeFirst();
                        for (Part part : admitted.parts) {
                            if (sends.peekFirst() != part.pending || part.end <= part.pending.offset) throw new IllegalStateException("Shared ReSync Send Queue Changed");
                            part.pending.offset = part.end;
                            if (part.end == part.pending.bytes.length) {
                                sends.removeFirst();
                                queuedBytes -= part.pending.bytes.length;
                                completed.add(part.pending);
                            }
                        }
                        sendSequence = admitted.sequence;
                    }
                    available = sendReady;
                }
                completed.forEach(value -> value.tracker.sentFrame());
                available.run();
                scheduleDrain();
                wakePoll();
            } catch (Throwable problem) { fail(problem); }
        });
    }

    private void retryBatch(Batch batch, int attempt, Throwable failure) {
        if (attempt < 4 && retryable(failure, true)) {
            retry(() -> sendBatch(batch, attempt + 1), attempt);
        } else fail(failure);
    }

    private void sendPart(Pending pending, int offset) {
        int end = Math.min(pending.bytes.length, offset + chunkBytes);
        JsonObject arguments = arguments();
        synchronized (this) {
            if (!isOpen() || sends.peekFirst() != pending) return;
            arguments.addProperty("sequence", Long.toString(sendSequence));
        }
        arguments.addProperty("offset", offset);
        arguments.addProperty("content", Base64.getEncoder().encodeToString(Arrays.copyOfRange(pending.bytes, offset, end)));
        arguments.addProperty("last", end == pending.bytes.length);
        sendPart(pending, end, arguments, 0);
    }

    private void sendPart(Pending pending, int end, JsonObject arguments, int attempt) {
        synchronized (this) { if (!isOpen() || sends.peekFirst() != pending) return; }
        Async<JsonObject> request;
        try { request = requests.apply("resync.send", arguments.deepCopy()); }
        catch (Throwable failure) { retryPart(pending, end, arguments, attempt, failure); return; }
        synchronized (this) {
            if (!isOpen() || sends.peekFirst() != pending) { request.cancel(); return; }
            sendingRequest = request;
        }
        request.whenComplete((result, failure) -> {
            synchronized (this) {
                if (sendingRequest != request || !isOpen() || sends.peekFirst() != pending) return;
                sendingRequest = null;
            }
            if (failure != null) { retryPart(pending, end, arguments, attempt, failure); return; }
            try {
                if (result.size() != 1 || CollaborationWire.integer(result, "offset", -1, 0, pending.bytes.length) != end) {
                    throw new IllegalStateException("Shared ReSync Send Receipt Changed");
                }
                if (end < pending.bytes.length) { scheduler.execute(() -> sendPart(pending, end)); return; }
                Runnable available;
                synchronized (this) {
                    if (!isOpen() || sends.peekFirst() != pending) return;
                    sends.removeFirst();
                    queuedBytes -= pending.bytes.length;
                    sendSequence = Math.incrementExact(sendSequence);
                    sending = false;
                    available = sendReady;
                }
                pending.tracker.sentFrame();
                available.run();
                scheduleDrain();
                wakePoll();
            } catch (Throwable problem) { fail(problem); }
        });
    }

    private void retryPart(Pending pending, int end, JsonObject arguments, int attempt, Throwable failure) {
        if (attempt < 4 && retryable(failure, false)) {
            retry(() -> sendPart(pending, end, arguments, attempt + 1), attempt);
        } else fail(failure);
    }

    private void wakePoll() {
        Runnable wake;
        TaskScheduler.ScheduledTask scheduled;
        synchronized (this) {
            if (!isOpen() || pollActive || !pollScheduled) return;
            scheduled = pollTask;
            pollTask = null;
            pollScheduled = false;
            wake = presentationWake;
            presentationWake = null;
        }
        if (scheduled != null) scheduled.cancel();
        if (wake != null) ScreenManager.getInstance().removePresentationListener(wake);
        poll();
    }

    private void schedulePoll(Duration delay) {
        Runnable wake = null;
        synchronized (this) {
            if (!isOpen() || pollActive || pollScheduled) return;
            pollScheduled = true;
            if (!delay.isZero() && delay.toMillis() >= 1_000L && !Presentation.active()) {
                wake = () -> { if (Presentation.active()) wakePoll(); };
                presentationWake = wake;
            }
        }
        if (wake != null) {
            ScreenManager.getInstance().addPresentationListener(wake);
            if (Presentation.active()) {
                wakePoll();
                return;
            }
        }
        try {
            boolean[] ran = {false};
            TaskScheduler.ScheduledTask scheduled = scheduler.schedule(() -> {
                Runnable previous;
                synchronized (this) {
                    ran[0] = true;
                    if (!pollScheduled) return;
                    pollScheduled = false;
                    pollTask = null;
                    previous = presentationWake;
                    presentationWake = null;
                }
                if (previous != null) ScreenManager.getInstance().removePresentationListener(previous);
                poll();
            }, delay);
            boolean keep;
            synchronized (this) {
                keep = !ran[0] && pollScheduled && isOpen();
                if (keep) pollTask = scheduled;
            }
            if (!keep) scheduled.cancel();
        } catch (Throwable failure) { fail(failure); }
    }

    private void poll() {
        JsonObject arguments;
        int bytes;
        int count;
        synchronized (this) {
            if (!isOpen() || pollActive || !pollCredit && !retainedFrames.isEmpty()) return;
            bytes = (int) Math.min(replyBytes, 2L * ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES - retainedBytes - received.size());
            count = 32 - retainedFrames.size();
            if (bytes < 1 || count < 1) return;
            pollActive = true;
            arguments = arguments();
            arguments.addProperty("sequence", Long.toString(receiveSequence));
            arguments.addProperty("offset", received.size());
            if (pollCredit) {
                arguments.addProperty("maxBytes", bytes);
                arguments.addProperty("maxFrames", count);
            }
        }
        poll(arguments, bytes, count, 0);
    }

    private void poll(JsonObject arguments, int bytes, int count, int attempt) {
        synchronized (this) { if (!isOpen() || !pollActive) return; }
        Async<JsonObject> request;
        try { request = requests.apply("resync.poll", arguments.deepCopy()); }
        catch (Throwable failure) { retryPoll(arguments, bytes, count, attempt, failure); return; }
        synchronized (this) {
            if (!isOpen()) { request.cancel(); return; }
            polling = request;
        }
        request.whenComplete((result, failure) -> {
            synchronized (this) {
                if (polling != request || !isOpen()) return;
                polling = null;
            }
            if (failure != null) { retryPoll(arguments, bytes, count, attempt, failure); return; }
            try {
                boolean content;
                synchronized (this) {
                    JsonArray parts = new JsonArray();
                    if (result.has("frames")) {
                        if (!frameBatch || result.size() != 1 || !result.get("frames").isJsonArray()) throw new IllegalArgumentException("Shared ReSync Batch Is Invalid");
                        parts = result.getAsJsonArray("frames");
                        if (parts.isEmpty() || parts.size() > count) throw new IllegalArgumentException("Shared ReSync Batch Is Invalid");
                    } else if (result.has("content")) parts.add(result);
                    else if (result.size() != 0) throw new IllegalArgumentException("Shared ReSync Poll Is Invalid");
                    content = !parts.isEmpty();
                    int total = 0;
                    for (int index = 0; index < parts.size(); index++) {
                        JsonObject part = parts.get(index).getAsJsonObject();
                        if (part.size() != 4 || !Long.toString(receiveSequence).equals(CollaborationWire.string(part, "sequence"))
                                || CollaborationWire.integer(part, "offset", -1, 0, ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES) != received.size()) {
                            throw new IllegalStateException("Shared ReSync Receive Cursor Changed");
                        }
                        String encoded = CollaborationWire.string(part, "content");
                        if (encoded.length() > 4 * ((bytes + 2) / 3)) throw new IllegalArgumentException("Shared ReSync Frame Is Too Large");
                        byte[] decoded = Base64.getDecoder().decode(encoded);
                        total = Math.addExact(total, decoded.length);
                        if (decoded.length == 0 || total > bytes || (long) received.size() + decoded.length > ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES
                                || retainedBytes + received.size() + decoded.length > 2L * ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES) {
                            throw new IllegalArgumentException("Shared ReSync Frame Is Too Large");
                        }
                        received.write(decoded, 0, decoded.length);
                        if (CollaborationWire.bool(part, "last")) {
                            if (received.size() < 12 || retainedFrames.size() >= 32) throw new IllegalArgumentException("Shared ReSync Frame Is Invalid");
                            byte[] frame = received.toByteArray();
                            retainedFrames.addLast(frame);
                            retainedBytes += frame.length;
                            received.reset();
                            receiveSequence = Math.incrementExact(receiveSequence);
                        } else if (index + 1 != parts.size()) throw new IllegalArgumentException("Shared ReSync Batch Is Invalid");
                    }
                    pollActive = false;
                }
                publishFrames();
                schedulePoll(content ? Duration.ZERO : Presentation.active() ? Duration.ofMillis(10) : Duration.ofSeconds(5));
            } catch (Throwable problem) { fail(problem); }
        });
    }

    private void retryPoll(JsonObject arguments, int bytes, int count, int attempt, Throwable failure) {
        if (attempt < 4 && retryable(failure, false)) {
            retry(() -> poll(arguments, bytes, count, attempt + 1), attempt);
        } else fail(failure);
    }

    private void retry(Runnable operation, int attempt) {
        try { scheduler.schedule(operation, Duration.ofMillis(100L << attempt)); }
        catch (Throwable failure) { fail(failure); }
    }

    private static boolean retryable(Throwable failure, boolean retained) {
        if (!(failure instanceof Failure typed) || !typed.retryable()) return false;
        if (Set.of("BUSY", "RATE_LIMIT").contains(typed.code())) return typed.operationId().isEmpty() && typed.requestIdentity().isEmpty();
        return retained && "TIMEOUT".equals(typed.code());
    }

    private void publishFrames() {
        synchronized (this) {
            if (!isOpen() || publishing || retainedFrames.isEmpty()) return;
            publishing = true;
        }
        scheduler.execute(this::publishFrame);
    }

    private void publishFrame() {
        try {
            for (int delivered = 0; delivered < RECEIVE_BATCH; delivered++) {
                byte[] frame;
                Predicate<byte[]> handler;
                synchronized (this) {
                    if (!isOpen() || retainedFrames.isEmpty()) { publishing = false; return; }
                    frame = retainedFrames.peekFirst();
                    handler = frames;
                }
                if (!handler.test(frame.clone())) {
                    scheduler.schedule(this::publishFrame, Duration.ofMillis(10));
                    return;
                }
                synchronized (this) {
                    if (!isOpen() || retainedFrames.peekFirst() != frame) return;
                    retainedFrames.removeFirst();
                    retainedBytes -= frame.length;
                }
                schedulePoll(Duration.ZERO);
            }
            scheduler.execute(this::publishFrame);
        } catch (Throwable failure) { fail(failure); }
    }

    private JsonObject arguments() {
        JsonObject result = new JsonObject();
        result.addProperty("connection", connection);
        return result;
    }

    private void fail(Throwable failure) {
        Consumer<Throwable> handler;
        synchronized (this) { if (state == State.CLOSED || state == State.FAILED) return; handler = errors; }
        finish(State.FAILED, failure.getMessage() == null ? "Shared ReSync Connection Failed" : failure.getMessage());
        handler.accept(failure);
    }

    @Override public void close() { finish(State.CLOSED, "Shared ReSync Connection Closed"); }

    private void finish(State terminal, String description) {
        Runnable callback;
        Consumer<String> reasonHandler;
        Pending[] pending;
        Async<JsonObject> poll;
        TaskScheduler.ScheduledTask scheduledPoll;
        Runnable wake;
        List<Async<JsonObject>> pendingRequests = new ArrayList<>();
        synchronized (this) {
            if (state == State.CLOSED || state == State.FAILED) return;
            state = terminal;
            reason = description;
            callback = closed;
            reasonHandler = reasons;
            pending = sends.toArray(Pending[]::new);
            sends.clear();
            queuedBytes = 0;
            received.reset();
            retainedFrames.clear();
            retainedBytes = 0;
            publishing = false;
            pollActive = false;
            pollScheduled = false;
            scheduledPoll = pollTask;
            pollTask = null;
            wake = presentationWake;
            presentationWake = null;
            for (Batch batch : batches) if (batch.request != null) pendingRequests.add(batch.request);
            batches.clear();
            if (sendingRequest != null) pendingRequests.add(sendingRequest);
            sendingRequest = null;
            poll = polling;
            polling = null;
        }
        if (scheduledPoll != null) scheduledPoll.cancel();
        if (wake != null) ScreenManager.getInstance().removePresentationListener(wake);
        if (poll != null) poll.cancel();
        pendingRequests.forEach(Async::cancel);
        try { reasonHandler.accept(description); }
        finally {
            for (Pending value : pending) value.tracker.fail(description);
            try { if (active.getAsBoolean()) requests.apply("resync.close", arguments()); }
            finally { callback.run(); }
        }
    }

    private record Part(Pending pending, int end) { }
    private static final class Batch {
        private final JsonObject arguments;
        private final List<Part> parts;
        private final long batch;
        private final long sequence;
        private final int offset;
        private boolean acknowledged;
        private Async<JsonObject> request;

        private Batch(JsonObject arguments, List<Part> parts, long batch, long sequence, int offset) {
            this.arguments = arguments;
            this.parts = parts;
            this.batch = batch;
            this.sequence = sequence;
            this.offset = offset;
        }
    }

    private static final class Pending {
        private final byte[] bytes;
        private final SendTracker tracker;
        private int offset;
        private int reserved;
        private Pending(byte[] bytes, Consumer<SendResult> callback, int frames, long queuedBytes) {
            this.bytes = bytes;
            tracker = new SendTracker(System.nanoTime(), 1, bytes.length, frames, queuedBytes, callback);
        }
    }
}
