package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CollaborationWire;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFrameTransport;
import redxax.oxy.remotely.data.flow.ReSyncProtocolContract;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class CollaborationReSyncTransport implements ReSyncFrameTransport {
    private static final int CHUNK_BYTES = 32768;
    private final CollaborationGuestTarget target;
    private final TaskScheduler scheduler;
    private final String connection;
    private final int chunkBytes;
    private final int replyBytes;
    private final ArrayDeque<Pending> sends = new ArrayDeque<>();
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();
    private Predicate<byte[]> frames = ignored -> true;
    private byte[] retainedFrame;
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
    private Async<JsonObject> polling;

    private CollaborationReSyncTransport(CollaborationGuestTarget target, TaskScheduler scheduler, String connection, int negotiatedChunkBytes, int negotiatedReplyBytes) {
        this.target = target;
        this.scheduler = scheduler;
        this.connection = connection;
        chunkBytes = Math.max(1, Math.min(negotiatedChunkBytes, (target.maxMessageBytes() - 2048) / 4 * 3));
        replyBytes = negotiatedReplyBytes;
    }

    public static Async<Void> open(CollaborationGuestTarget target, FlowManager flows, TaskScheduler scheduler) {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("chunkBytes", CHUNK_BYTES);
        arguments.addProperty("frameReplies", true);
        return target.request("resync.open", "/", arguments).thenCompose(result -> {
            CollaborationReSyncTransport transport = new CollaborationReSyncTransport(target, scheduler, CollaborationWire.string(result, "connection"),
                    CollaborationWire.integer(result, "chunkBytes", 8192, 1, CHUNK_BYTES),
                    CollaborationWire.integer(result, "replyBytes", CHUNK_BYTES, 1, ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES));
            target.reSync(transport, CollaborationWire.string(result, "serverId"));
            return flows.openNetworkReSyncStudio(CollaborationWire.string(result, "serverId"), target.name(),
                    CollaborationWire.string(result, "credential"), transport, target::active)
                    .whenComplete((ignored, failure) -> { if (failure != null) transport.close(); });
        });
    }

    @Override public synchronized void setFrameHandler(Consumer<byte[]> handler) { Objects.requireNonNull(handler); frames = frame -> { handler.accept(frame); return true; }; }
    @Override public synchronized void setFrameAdmissionHandler(Predicate<byte[]> handler) { frames = Objects.requireNonNull(handler); }
    @Override public synchronized void setCloseHandler(Runnable handler) { closed = Objects.requireNonNull(handler); }
    @Override public synchronized void setOpenHandler(Runnable handler) { opened = Objects.requireNonNull(handler); }
    @Override public synchronized void setErrorHandler(Consumer<Throwable> handler) { errors = Objects.requireNonNull(handler); }
    @Override public synchronized void setCloseReasonHandler(Consumer<String> handler) { reasons = Objects.requireNonNull(handler); }
    @Override public synchronized void setSendReadyHandler(Runnable handler) { sendReady = Objects.requireNonNull(handler); }
    @Override public synchronized State state() { return state; }
    @Override public synchronized String closeReason() { return reason; }
    @Override public synchronized boolean isOpen() { return state == State.OPEN && target.active(); }
    @Override public boolean reusableAfterDisconnect() { return false; }

    @Override public void connect() {
        Runnable callback;
        synchronized (this) {
            if (state != State.NEW) return;
            if (!target.active()) { fail(new IllegalStateException("Collaboration Session Has Ended")); return; }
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
        drain();
        return SendAdmission.ACCEPTED;
    }

    private void drain() {
        Pending pending;
        synchronized (this) {
            if (sending || !isOpen() || sends.isEmpty()) return;
            sending = true;
            pending = sends.peekFirst();
        }
        sendPart(pending, 0);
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
        target.request("resync.send", "/", arguments).whenComplete((result, failure) -> {
            if (failure != null) { fail(failure); return; }
            try {
            if (CollaborationWire.integer(result, "offset", -1, 0, pending.bytes.length) != end) {
                fail(new IllegalStateException("Shared ReSync Send Receipt Changed"));
                return;
            }
            if (end < pending.bytes.length) { scheduler.execute(() -> sendPart(pending, end)); return; }
            Runnable available;
            synchronized (this) {
                if (sends.peekFirst() != pending) return;
                sends.removeFirst();
                queuedBytes -= pending.bytes.length;
                sendSequence = Math.incrementExact(sendSequence);
                sending = false;
                available = sendReady;
            }
            pending.tracker.sentFrame();
            available.run();
            scheduler.execute(this::drain);
            } catch (Throwable problem) { fail(problem); }
        });
    }

    private void poll() {
        JsonObject arguments = arguments();
        synchronized (this) {
            if (!isOpen() || polling != null || retainedFrame != null) return;
            arguments.addProperty("sequence", Long.toString(receiveSequence));
            arguments.addProperty("offset", received.size());
        }
        Async<JsonObject> request = target.request("resync.poll", "/", arguments);
        synchronized (this) { polling = request; }
        request.whenComplete((result, failure) -> {
            synchronized (this) { if (polling == request) polling = null; if (!isOpen()) return; }
            if (failure != null) { fail(failure); return; }
            try {
                byte[] complete = null;
                synchronized (this) {
                    if (result.has("content")) {
                        if (!Long.toString(receiveSequence).equals(CollaborationWire.string(result, "sequence"))
                                || CollaborationWire.integer(result, "offset", -1, 0, ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES) != received.size()) {
                            throw new IllegalStateException("Shared ReSync Receive Cursor Changed");
                        }
                        byte[] part = Base64.getDecoder().decode(CollaborationWire.string(result, "content"));
                        if (part.length > replyBytes || (long) received.size() + part.length > ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES) {
                            throw new IllegalArgumentException("Shared ReSync Frame Is Too Large");
                        }
                        received.write(part, 0, part.length);
                        if (CollaborationWire.bool(result, "last")) {
                            complete = received.toByteArray();
                            retainedFrame = complete;
                            received.reset();
                        }
                    }
                }
                if (complete != null) publishFrame();
                else scheduler.schedule(this::poll, Duration.ofMillis(result.has("content") ? 1 : 10));
            } catch (Throwable problem) { fail(problem); }
        });
    }

    private void publishFrame() {
        byte[] frame;
        Predicate<byte[]> handler;
        synchronized (this) {
            if (!isOpen() || retainedFrame == null) return;
            frame = retainedFrame;
            handler = frames;
        }
        try {
            if (!handler.test(frame.clone())) { scheduler.schedule(this::publishFrame, Duration.ofMillis(10)); return; }
            synchronized (this) {
                if (!isOpen() || retainedFrame != frame) return;
                retainedFrame = null;
                receiveSequence = Math.incrementExact(receiveSequence);
            }
            scheduler.execute(this::poll);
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
            retainedFrame = null;
            poll = polling;
            polling = null;
        }
        if (poll != null) poll.cancel();
        for (Pending value : pending) value.tracker.fail(description);
        if (target.active()) target.request("resync.close", "/", arguments());
        try { reasonHandler.accept(description); }
        finally { callback.run(); }
    }

    private static final class Pending {
        private final byte[] bytes;
        private final SendTracker tracker;
        private Pending(byte[] bytes, Consumer<SendResult> callback, int frames, long queuedBytes) {
            this.bytes = bytes;
            tracker = new SendTracker(System.nanoTime(), 1, bytes.length, frames, queuedBytes, callback);
        }
    }
}
