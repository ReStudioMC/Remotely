package redxax.oxy.remotely.util;

import org.junit.jupiter.api.Test;
import restudio.rescreen.platform.Async;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrowserWorkSerialExecutorTest {
    @Test
    void failedTaskDoesNotStrandQueuedWorkOrLaterSubmissions() {
        Async.Snapshot platform = Async.snapshot();
        ArrayDeque<Runnable> turns = new ArrayDeque<>();
        try {
            Async.installExecutor(turns::addLast, ignored -> { });
            for (BrowserWork.Executor worker : List.of(BrowserWork.serialExecutor(), BrowserWork.serialYieldingExecutor())) {
                List<Integer> completed = new ArrayList<>();
                try {
                    worker.execute(() -> { throw new AssertionError("Task Failed"); });
                    worker.execute(() -> completed.add(1));
                    while (!turns.isEmpty()) turns.removeFirst().run();
                    assertEquals(List.of(1), completed);
                    worker.execute(() -> { throw new AssertionError("Last Task Failed"); });
                    while (!turns.isEmpty()) turns.removeFirst().run();
                    worker.execute(() -> completed.add(2));
                    while (!turns.isEmpty()) turns.removeFirst().run();
                    assertEquals(List.of(1, 2), completed);
                    worker.shutdown();
                    assertTrue(worker.isTerminated());
                } finally {
                    worker.shutdownNow();
                    turns.clear();
                }
            }
        } finally {
            Async.restore(platform);
        }
    }

    @Test
    void yieldingSerialExecutorReturnsToTheSchedulerBetweenQueuedTasks() {
        Async.Snapshot platform = Async.snapshot();
        ArrayDeque<Runnable> turns = new ArrayDeque<>();
        BrowserWork.Executor worker = BrowserWork.serialYieldingExecutor();
        List<Integer> completed = new ArrayList<>();
        try {
            Async.installExecutor(turns::addLast, ignored -> { });
            worker.execute(() -> completed.add(1));
            worker.execute(() -> completed.add(2));
            worker.execute(() -> completed.add(3));
            assertEquals(1, turns.size());
            turns.removeFirst().run();
            assertEquals(List.of(1), completed);
            assertEquals(1, turns.size());
            turns.removeFirst().run();
            assertEquals(List.of(1, 2), completed);
            assertEquals(1, turns.size());
            turns.removeFirst().run();
            assertEquals(List.of(1, 2, 3), completed);
            assertTrue(turns.isEmpty());
        } finally {
            worker.shutdownNow();
            Async.restore(platform);
        }
    }

    @Test
    void serialExecutorPreservesSubmissionOrderOnAParallelAsyncPool() throws Exception {
        Async.Snapshot platform = Async.snapshot();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        BrowserWork.Executor worker = BrowserWork.serialExecutor();
        List<Integer> completed = new ArrayList<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(8);
        AtomicInteger overlapping = new AtomicInteger();
        try {
            Async.installExecutor(pool::execute, ignored -> Thread.currentThread().interrupt());
            worker.execute(() -> {
                started.countDown();
                record(completed, overlapping, 0);
                finished.countDown();
            });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            for (int index = 1; index <= 7; index++) {
                int value = index;
                worker.execute(() -> {
                    record(completed, overlapping, value);
                    finished.countDown();
                });
            }
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7), completed);
            assertEquals(0, overlapping.get());
        } finally {
            worker.shutdownNow();
            Async.restore(platform);
            pool.shutdownNow();
        }
    }

    private static void record(List<Integer> completed, AtomicInteger overlapping, int value) {
        if (overlapping.getAndIncrement() != 0) {
            throw new IllegalStateException("Serial executor ran overlapping work");
        }
        try {
            Thread.sleep(5L);
            synchronized (completed) {
                completed.add(value);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        } finally {
            overlapping.decrementAndGet();
        }
    }
}
