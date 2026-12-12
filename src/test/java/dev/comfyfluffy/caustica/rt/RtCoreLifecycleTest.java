package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class RtCoreLifecycleTest {
    @Test
    void framePresenterInvalidatesAndDiscardsStaleSwapchainPresents() throws ReflectiveOperationException {
        RtFramePresenter presenter = newPresenter();
        Field pendingCount = RtFramePresenter.class.getDeclaredField("pendingCount");
        Field pendingSwapchain = RtFramePresenter.class.getDeclaredField("pendingSwapchain");
        pendingCount.setAccessible(true);
        pendingSwapchain.setAccessible(true);

        pendingCount.setInt(presenter, 2);
        pendingSwapchain.setLong(presenter, 0x1001L);
        presenter.invalidateSwapchain();
        assertEquals(0, pendingCount.getInt(presenter));
        assertEquals(0L, pendingSwapchain.getLong(presenter));

        // Mismatched swapchain must drop stale queued presents without calling vkQueuePresentKHR.
        pendingCount.setInt(presenter, 2);
        pendingSwapchain.setLong(presenter, 0x1001L);
        presenter.flushPendingPresents(0x2002L, null);
        assertEquals(0, pendingCount.getInt(presenter));
        assertEquals(0L, pendingSwapchain.getLong(presenter));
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

    private static RtFramePresenter newPresenter() throws ReflectiveOperationException {
        Constructor<RtFramePresenter> ctor = RtFramePresenter.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private static RtReflex newReflex() throws ReflectiveOperationException {
        Constructor<RtReflex> ctor = RtReflex.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }
}
