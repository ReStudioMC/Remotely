package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import restudio.rebase.resync.ReSyncFrameCodec;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.resync.protocol.ReSyncProtocolContract;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CollaborationReSyncTransportTest {
    @Test
    void orderedRepliesSurviveConsumerBackpressureWithBatchAndLegacyHosts() {
        for (boolean batch : List.of(false, true)) {
            Queue queue = new Queue();
            List<byte[]> source = new ArrayList<>();
            for (int index = 0; index < 3; index++) source.add(new ReSyncFrameCodec().encode(
                    ReSyncProtocolContract.MESSAGE_PROTOCOL_ENVELOPE, new byte[]{(byte) index}, (short) 0, index));
            List<String> polls = new ArrayList<>();
            CollaborationReSyncTransport transport = new CollaborationReSyncTransport((action, arguments) -> {
                if (!action.equals("resync.poll")) return Async.completed(new JsonObject());
                String sequence = arguments.get("sequence").getAsString();
                polls.add(sequence);
                assertEquals(0, arguments.get("offset").getAsInt());
                int first = Integer.parseInt(sequence) - 1;
                if (first == source.size()) return Async.pending();
                JsonArray frames = new JsonArray();
                for (int index = first; index < (batch ? source.size() : first + 1); index++) {
                    JsonObject part = new JsonObject();
                    part.addProperty("sequence", Integer.toString(index + 1));
                    part.addProperty("offset", 0);
                    part.addProperty("content", Base64.getEncoder().encodeToString(source.get(index)));
                    part.addProperty("last", true);
                    frames.add(part);
                }
                JsonObject result = new JsonObject();
                if (batch) result.add("frames", frames);
                else result = frames.get(0).getAsJsonObject();
                return Async.completed(result);
            }, () -> true, 65520, queue, "connection", 32768, 1024, batch);
            List<byte[]> received = new ArrayList<>();
            AtomicBoolean ready = new AtomicBoolean();
            transport.setFrameAdmissionHandler(frame -> {
                if (received.size() == 1 && !ready.get()) return false;
                received.add(frame);
                return true;
            });
            try {
                transport.connect();
                for (int step = 0; !queue.jobs.isEmpty() && step < 5; step++) queue.jobs.removeFirst().run();
                assertEquals(1, received.size());
                assertEquals(batch ? List.of("1") : List.of("1", "2"), polls);
                ready.set(true);
                for (int step = 0; !queue.jobs.isEmpty() && step < 10; step++) queue.jobs.removeFirst().run();
                assertTrue(queue.jobs.isEmpty());
                assertEquals(source.size(), received.size());
                for (int index = 0; index < source.size(); index++) assertArrayEquals(source.get(index), received.get(index));
                assertEquals(batch ? List.of("1", "4") : List.of("1", "2", "3", "4"), polls);
            } finally { transport.close(); }
        }
    }

    private static final class Queue implements TaskScheduler {
        private final ArrayDeque<Runnable> jobs = new ArrayDeque<>();
        @Override public void execute(Runnable task) { jobs.addLast(task); }
        @Override public ScheduledTask schedule(Runnable task, Duration delay) {
            jobs.addLast(task);
            return new ScheduledTask() {
                @Override public boolean cancel() { return jobs.remove(task); }
                @Override public boolean isCancelled() { return !jobs.contains(task); }
            };
        }
        @Override public ScheduledTask scheduleAtFixedRate(Runnable task, Duration delay, Duration period) { return schedule(task, delay); }
    }
}
