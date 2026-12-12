package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RtFrameContinuityTest {
    @Test
    void capturesRequireTheExactWorldAndSuccessfulFrameEvenAtTheSameResolution() {
        var state = new RtFrameContinuity();
        Object a = new String("same dimension");
        Object b = new String("same dimension");
        state.beginFrame();
        state.publish(a, 7, false);
        assertTrue(state.canCapture(a, 7));
        assertFalse(state.canCapture(b, 7));
        assertFalse(state.canCapture(a, 8));
        state.invalidate();
        assertFalse(state.canCapture(a, 7));
        state.beginFrame();
        assertFalse(state.canCapture(b, 8)); // vanilla fallback
        state.publish(b, 8, false);
        assertTrue(state.canCapture(b, 8));
        state.beginFrame(); // no world render or new composite serial
        assertFalse(state.canCapture(b, 8));
        assertFalse(state.canCapture(null, 8));
    }

    @Test
    void debugStillAllowsSceneCaptureButBreaksTheGenerationInputPair() {
        var state = new RtFrameContinuity();
        Object level = new Object();
        state.beginFrame();
        state.publish(level, 1, false);
        assertTrue(state.resetNeeded());
        state.generatedBatch();
        state.beginFrame();
        state.publish(level, 2, false);
        assertTrue(state.canGenerate(level, 2));
        assertFalse(state.resetNeeded());
        state.generatedBatch();
        for (int i = 3; i <= 5; i++) {
            state.beginFrame();
            state.publish(level, i, true);
            assertTrue(state.canCapture(level, i));
            assertFalse(state.canGenerate(level, i));
        }
        state.beginFrame();
        state.publish(level, 6, false);
        assertTrue(state.canGenerate(level, 6));
        assertTrue(state.resetNeeded());
    }

    @Test
    void skippedOrIncompleteGenerationMustResetEvenWhenRtRendered() {
        var state = new RtFrameContinuity();
        Object level = new Object();
        state.beginFrame();
        state.publish(level, 1, false);
        state.generatedBatch();
        state.beginFrame();
        state.publish(level, 2, false);
        assertFalse(state.resetNeeded());
        state.beginFrame(); // previous present omitted or only a prefix evaluated
        state.publish(level, 3, false);
        assertTrue(state.resetNeeded());
        state.generatedBatch();
        state.invalidate();
        assertFalse(state.canGenerate(level, 3));
        assertTrue(state.resetNeeded());
    }

    @Test
    void waterMotionUsesTheMonotonicDeltaAcrossThePeriodicPhaseWrap() {
        var clock = new RtWaveClock();
        long hour = 3_600_000_000_000L;
        float first = clock.advance(hour - 8_000_000L);
        assertEquals(first, clock.previousPhase());
        float next = clock.advance(hour + 3_000_000L);
        assertEquals(0.003f, next, 0.000001f);
        assertEquals(-0.008f, clock.previousPhase(), 0.000001f);
        assertEquals(0.011f, next - clock.previousPhase(), 0.000001f);
        float paused = clock.advance(hour + 300_000_000L);
        assertEquals(paused, clock.previousPhase());
        clock.reset();
        float reset = clock.advance(hour + 310_000_000L);
        assertEquals(reset, clock.previousPhase());
    }
}
