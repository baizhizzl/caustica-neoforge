package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class RtBuildQueueTest {
    @Test
    void cancelledWorkerRetainsCapacityThroughReadyAndDeferredRetirement() throws Exception {
        var queue = new RtBuildQueue<RtBuildQueue.Ticket>();
        var ticket = queue.acquire(1);
        assertNotNull(ticket);
        var latch = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var worker = executor.submit(() -> {
                assertTrue(latch.await(5, TimeUnit.SECONDS));
                assertFalse(ticket.current());
                return queue.complete(ticket, ticket);
            });
            ticket.cancel();
            try {
                for (int n = 0; n < 128; n++) assertNull(queue.acquire(1));
            } finally {
                latch.countDown();
            }
            assertTrue(worker.get(5, TimeUnit.SECONDS));
        }
        assertNull(queue.acquire(1));
        var gpu = new ArrayDeque<Runnable>();
        queue.drain(1, task -> gpu.add(() -> task.retire(() -> {})));
        assertTrue(queue.isEmpty());
        assertNull(queue.acquire(1));
        gpu.remove().run();
        assertEquals(1, queue.available(1));
        assertThrows(IllegalStateException.class, ticket::release);
    }

    @Test
    void staleResultsSpendExactlyOneCompletionEach() {
        var queue = new RtBuildQueue<RtBuildQueue.Ticket>();
        for (int i = 0; i < 128; i++) {
            var ticket = queue.acquire(128);
            if (i < 127) ticket.cancel();
            assertTrue(queue.complete(ticket, ticket));
        }
        for (int i = 1; i <= 128; i++) {
            assertFalse(queue.isEmpty());
            boolean last = i == 128;
            queue.drain(1, task -> {
                assertEquals(last, task.current());
                task.release();
            });
            assertEquals(i, queue.available(128));
        }
        assertTrue(queue.isEmpty());
    }

    @Test
    void lateAndAlreadyQueuedResultsBothRetireExactlyOnceAcrossWorldChanges() {
        var queue = new RtBuildQueue<RtBuildQueue.Ticket>();
        var before = queue.acquire(2);
        var after = queue.acquire(2);
        assertTrue(queue.complete(before, before));
        queue.detach();
        assertFalse(before.current());
        assertFalse(after.current());
        assertFalse(queue.complete(after, after));
        var destroyed = new AtomicInteger();
        after.retire(destroyed::incrementAndGet);
        queue.drain(2, task -> task.retire(destroyed::incrementAndGet));
        assertEquals(2, destroyed.get());
        assertTrue(queue.isEmpty());
        assertEquals(2, queue.available(2));
        assertThrows(IllegalStateException.class, () -> queue.complete(after, after));
        assertTrue(queue.acquire(1).current());
    }

    @Test
    void failedSubmitAndThrowingRetireRestoreCapacity() {
        var queue = new RtBuildQueue<RtBuildQueue.Ticket>();
        assertNull(queue.acquire(0));
        var rejected = queue.acquire(1);
        rejected.release(); // rejected before a worker owns the job
        var failed = queue.acquire(1);
        assertTrue(queue.complete(failed, failed));
        assertThrows(IllegalArgumentException.class, () -> queue.drain(1, task ->
                task.retire(() -> { throw new IllegalArgumentException("simulated retirement failure"); })));
        assertEquals(1, queue.available(1));
    }

    @Test
    void bothQueuesGetFirstChoiceEvenAtCapOne() {
        var queue = new RtBuildQueue<>();
        int missing = 0;
        for (int pass = 0; pass < 500; pass++) {
            if (queue.missingFirst(true, true)) missing++;
        }
        assertEquals(250, missing);
        assertTrue(queue.missingFirst(false, true));
        assertFalse(queue.missingFirst(true, false));
    }
}
