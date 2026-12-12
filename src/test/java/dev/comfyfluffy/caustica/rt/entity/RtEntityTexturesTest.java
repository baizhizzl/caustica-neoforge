package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtEntityTexturesTest {
    private static final class StubTextureView implements GpuTextureView {
        private boolean closed;

        @Override public boolean isClosed() { return closed; }
        @Override public void close() { closed = true; }
        @Override public GpuTexture texture() { return null; }
        @Override public int baseMipLevel() { return 0; }
        @Override public int mipLevels() { return 1; }
        @Override public int getWidth(int mipLevel) { return 16; }
        @Override public int getHeight(int mipLevel) { return 16; }
    }

    @Test
    void detectsClosedViewsImmediatelyAndInvalidatesRecycledSlotsByGeneration() {
        RtEntityTextures textures = new RtEntityTextures();
        textures.reset(16);

        assertEquals(0L, textures.slotGeneration(0));
        assertTrue(textures.isSlotValid(0, 0L));

        StubTextureView first = new StubTextureView();
        int slot1 = textures.registerTextureView(first, 0x1001L);
        assertEquals(1, slot1);
        long gen1 = textures.slotGeneration(slot1);
        assertTrue(gen1 > 0L);
        assertTrue(textures.isSlotValid(slot1, gen1));

        // Closing the view invalidates the slot immediately, before advanceFrameAndSweep() runs.
        first.close();
        assertFalse(textures.isSlotValid(slot1, gen1));
        assertEquals(-1L, textures.slotGeneration(slot1));

        // A new view reusing the same VkImageView handle retires slot 1 and takes slot 2.
        StubTextureView sameHandle = new StubTextureView();
        int slot2 = textures.registerTextureView(sameHandle, 0x1001L);
        assertEquals(2, slot2);
        long gen2 = textures.slotGeneration(slot2);
        assertTrue(gen2 > gen1);
        assertTrue(textures.isSlotValid(slot2, gen2));

        // After RECYCLE_DELAY_FRAMES (4) frames, slot 1 is recycled with a strictly newer generation.
        for (int frame = 0; frame < 4; frame++) {
            textures.advanceFrameAndSweep();
        }
        StubTextureView recycledView = new StubTextureView();
        int recycledSlot = textures.registerTextureView(recycledView, 0x2002L);
        assertEquals(slot1, recycledSlot);
        long gen3 = textures.slotGeneration(recycledSlot);
        assertTrue(gen3 > gen2);
        assertFalse(textures.isSlotValid(slot1, gen1));
        assertTrue(textures.isSlotValid(recycledSlot, gen3));
    }

    @Test
    void resetInvalidatesPriorSlotsWithoutReusingGenerations() {
        RtEntityTextures textures = new RtEntityTextures();
        textures.reset(16);

        StubTextureView before = new StubTextureView();
        int slotBefore = textures.registerTextureView(before, 0x3003L);
        long genBefore = textures.slotGeneration(slotBefore);
        assertTrue(textures.isSlotValid(slotBefore, genBefore));

        textures.reset(16);
        assertFalse(textures.isSlotValid(slotBefore, genBefore));

        StubTextureView after = new StubTextureView();
        int slotAfter = textures.registerTextureView(after, 0x3003L);
        assertEquals(slotBefore, slotAfter);
        long genAfter = textures.slotGeneration(slotAfter);
        assertNotEquals(genBefore, genAfter);
        assertFalse(textures.isSlotValid(slotAfter, genBefore));
        assertTrue(textures.isSlotValid(slotAfter, genAfter));
    }
}
