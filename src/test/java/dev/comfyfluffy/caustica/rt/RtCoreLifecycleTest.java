package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class RtCoreLifecycleTest {
    @Test
    void framePresenterInvalidatesAndDiscardsStaleSwapchainPresents() {
        RtFgBatch batch = new RtFgBatch();
        RtFramePresenter presenter = new RtFramePresenter(batch);
        assertTrue(batch.begin(0x1001L));
        queue(batch, 1);
        queue(batch, 2);
        presenter.invalidateSwapchain();
        assertFalse(batch.canPresent(0x1001L));
        assertTrue(presenter.needsSwapchainRecovery());
        presenter.swapchainRetired(null); // no native pool in this test
        assertTrue(batch.begin(0x1001L));
        queue(batch, 1);
        assertFalse(batch.canPresent(0x2002L));
        presenter.flushPendingPresents(0x2002L, null);
        assertFalse(batch.canPresent(0x1001L));
        assertTrue(presenter.needsSwapchainRecovery());
        presenter.swapchainRetired(null);
        assertTrue(batch.begin(0x2002L));
        assertFalse(batch.canPresent(0x2002L));
    }

    @Test
    void acquireWaitFailureMustDrainExactlyOnceBeforeRetiringThePool() {
        RtFgBatch batch = new RtFgBatch();
        RtFramePresenter presenter = new RtFramePresenter(batch);
        assertTrue(batch.begin(11));
        batch.acquired(2, 32);
        assertThrows(IllegalStateException.class, () -> batch.queued(42));
        batch.finish();
        assertEquals(32, batch.unconsumedAcquire());
        assertTrue(batch.needsRecovery());
        presenter.resetFailureLatch();
        assertFalse(batch.begin(11));
        assertThrows(IllegalStateException.class, () -> presenter.swapchainRetired(null));
        batch.waitQueued();
        assertEquals(0, batch.unconsumedAcquire());
        presenter.swapchainRetired(null);
        assertTrue(batch.begin(11)); // even a driver-recycled handle now refers to a fresh chain
    }

    @Test
    void recordingFailureAfterAcquireWaitPresentsOnlyTheFullyQueuedPrefix() {
        RtFgBatch batch = new RtFgBatch();
        assertTrue(batch.begin(11));
        queue(batch, 1);
        batch.acquired(2, 32);
        batch.waitQueued();
        batch.quarantine(); // encoding or signal registration failed for image 2
        assertTrue(batch.canPresent(11));
        assertEquals(1, batch.image());
        assertEquals(41, batch.signal());
        batch.presented();
        assertFalse(batch.canPresent(11));
        batch.finish();
        assertEquals(0, batch.unconsumedAcquire()); // no second wait on the same binary signal
        assertTrue(batch.needsRecovery());
        assertFalse(batch.begin(11));
    }

    @Test
    void halfPresentedBatchCannotReplayBinaryWaitsOrAcquireUntilRetirement() {
        RtFgBatch batch = new RtFgBatch();
        assertTrue(batch.begin(42));
        queue(batch, 0);
        queue(batch, 1);
        queue(batch, 2);
        batch.presented();
        assertEquals(1, batch.image());
        batch.finish(); // second vkQueuePresentKHR failed, third was never attempted
        assertTrue(batch.needsRecovery());
        assertFalse(batch.canPresent(42));
        assertFalse(batch.begin(42));
        batch.retired();
        assertTrue(batch.begin(42));
        assertFalse(batch.canPresent(42));
    }

    @Test
    void successfulBatchAndTimeoutWithoutAcquisitionDoNotForceReconfiguration() {
        RtFgBatch batch = new RtFgBatch();
        assertTrue(batch.begin(11));
        batch.finish(); // timed out before acquiring
        assertFalse(batch.needsRecovery());
        assertTrue(batch.begin(11));
        queue(batch, 2);
        queue(batch, 1);
        assertEquals(2, batch.image());
        batch.presented();
        assertEquals(1, batch.image());
        batch.presented();
        batch.finish();
        assertFalse(batch.needsRecovery());
        assertTrue(batch.begin(11));
    }

    private static void queue(RtFgBatch batch, int index) {
        batch.acquired(index, 30 + index);
        batch.waitQueued();
        batch.queued(40 + index);
    }

    @Test
    void reflexPresentIdSurvivesMidSessionDestroyAndResetsOnSwapchainInvalidation()
            throws ReflectiveOperationException {
        RtReflex reflex = newReflex();
        long first = reflex.consumePresentId();
        long second = reflex.consumePresentId();
        assertEquals(1L, first);
        assertEquals(2L, second);

        // Mid-session RT teardown preserves per-swapchain presentId monotonicity.
        reflex.destroy(null);
        long third = reflex.consumePresentId();
        assertEquals(3L, third);

        // Swapchain recreation/close resets the per-swapchain presentId sequence.
        reflex.invalidateSwapchain();
        assertEquals(1L, reflex.consumePresentId());
    }

    @Test
    void instanceLayerLoggingDeduplicatesByRequestedSummary() {
        VulkanDiagnostics.resetInstanceLayerLogStateForTest();
        try {
            String probeSummary = VulkanDiagnostics.formatInstanceLayerSummary(List.of());
            String validationSummary = VulkanDiagnostics.formatInstanceLayerSummary(
                    List.of("VK_LAYER_KHRONOS_validation"));

            assertTrue(VulkanDiagnostics.recordInstanceLayerSummary(probeSummary));
            assertFalse(VulkanDiagnostics.recordInstanceLayerSummary(probeSummary));
            assertTrue(VulkanDiagnostics.recordInstanceLayerSummary(validationSummary));
            assertFalse(VulkanDiagnostics.recordInstanceLayerSummary(validationSummary));
        } finally {
            VulkanDiagnostics.resetInstanceLayerLogStateForTest();
        }
    }

    private static RtReflex newReflex() throws ReflectiveOperationException {
        Constructor<RtReflex> ctor = RtReflex.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }
}
