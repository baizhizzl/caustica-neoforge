package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RtFramePlanTest {
    @Test
    void debugReplacesOnlyTheDisplayStageAndCannotPresentOldHdr() {
        var normal = RtFramePlan.create(0, true, true, true, true, true, 0.75f);
        var debug = RtFramePlan.create(5, true, true, true, true, true, 0.75f);
        assertTrue(normal.writeHdr());
        assertEquals(0.75f, normal.bloomStrength());
        assertFalse(normal.debug());
        assertTrue(debug.debug());
        assertFalse(debug.writeHdr());
        assertEquals(0f, debug.bloomStrength());
        assertEquals(normal.guideFlags(), debug.guideFlags());
        assertTrue(debug.reconstruct());
    }

    @Test
    void guidesFollowConsumersEvenWhileReconstructionWarmsUp() {
        for (int i = 0; i < 64; i++) {
            boolean rr = (i & 1) != 0, ready = (i & 2) != 0, fg = (i & 4) != 0;
            boolean auto = (i & 8) != 0, debug = (i & 16) != 0, hdr = (i & 32) != 0;
            var plan = RtFramePlan.create(debug ? 1 : 0, rr, ready, fg, auto, hdr, 0f);
            assertEquals(rr && ready, plan.reconstruct());
            assertEquals(!debug && hdr, plan.writeHdr());
            assertEquals(rr || debug, (plan.guideFlags() & 32) != 0);
            assertEquals(rr || debug || fg || auto, (plan.guideFlags() & 64) != 0);
            assertEquals(0, plan.guideFlags() & ~96);
        }
    }
}
