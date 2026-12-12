package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.gen.ExposureStateData;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;

import static org.junit.jupiter.api.Assertions.*;

final class RtPresentationResourcesTest {
    @Test
    void readbackCopyTargetsOnlyTheHostVisibleDestinationRange() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var barriers = RtExposure.hostReadBarrier(stack, 0x8123L);
            assertEquals(1, barriers.remaining());
            var barrier = barriers.get(0);
            assertEquals(VK10.VK_ACCESS_TRANSFER_WRITE_BIT, barrier.srcAccessMask());
            assertEquals(VK10.VK_ACCESS_HOST_READ_BIT, barrier.dstAccessMask());
            assertEquals(0x8123L, barrier.buffer());
            assertEquals(0L, barrier.offset());
            assertEquals(ExposureStateData.BYTE_SIZE, barrier.size());
            assertEquals(VK10.VK_QUEUE_FAMILY_IGNORED, barrier.srcQueueFamilyIndex());
            assertEquals(VK10.VK_QUEUE_FAMILY_IGNORED, barrier.dstQueueFamilyIndex());
        }
    }

    @Test
    void predictionUsesNewestCompletedSlotWhileExrUsesTheLastAcceptedCopy() {
        var ring = new RtExposureReadbacks(6);
        assertEquals(-1, ring.lastPublished());
        ring.published(0, 5);
        assertEquals(-1, ring.takeCompleted(4));
        assertEquals(0, ring.takeCompleted(5));
        ring.published(1, 11);
        ring.published(2, 13);
        ring.published(3, 17);
        assertEquals(2, ring.takeCompleted(15));
        assertEquals(3, ring.lastPublished());
        assertEquals(-1, ring.takeCompleted(15));
        assertEquals(3, ring.takeCompleted(17));
    }

    @Test
    void wrappingSlotsAndEpochResetNeverResurrectOldControllerState() {
        var ring = new RtExposureReadbacks(3);
        ring.published(0, 1);
        ring.published(1, 2);
        ring.published(2, 3);
        ring.published(0, 4);
        assertEquals(0, ring.takeCompleted(4)); // slot order is not submission order
        assertEquals(-1, ring.takeCompleted(3));
        ring.reset();
        assertEquals(-1, ring.lastPublished());
        assertEquals(-1, ring.takeCompleted(20));
        ring.published(2, 21);
        assertEquals(-1, ring.takeCompleted(20));
        assertEquals(2, ring.takeCompleted(21));
    }

    @Test
    void recycledNumericViewsNeverMaskIndependentHdrOrGuiReplacements() {
        var binding = new RtHdrCompositePipeline.Binding();
        assertFalse(binding.matches(1, 2, 3, 4, 5, 6));
        binding.remember(1, 2, 3, 4, 5, 6);
        assertTrue(binding.matches(1, 2, 3, 4, 5, 6));
        assertFalse(binding.matches(1, 2, 3, 4, 5, 7));
        binding.invalidate(); // FG 1x1 dummy to full-size, exact same numeric view
        assertFalse(binding.matches(1, 2, 3, 4, 5, 6));
        binding.remember(1, 2, 3, 4, 5, 6);
        assertTrue(binding.matches(1, 2, 3, 4, 5, 6));
    }
}
