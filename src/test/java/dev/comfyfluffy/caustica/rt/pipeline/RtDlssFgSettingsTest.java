package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.CausticaConfig;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RtDlssFgSettingsTest {
    @Test
    void requestedMfgWaitsForEnoughSwapchainImages() throws ReflectiveOperationException {
        RtDlssFg fg = backend(5);
        var setting = CausticaConfig.Rt.Fg.MULTI_FRAME_COUNT;
        int previous = setting.value();
        try {
            setting.set(5);
            fg.setSurfaceFrameLimits(2, 0);
            fg.setSwapchainFrameLimit(3, 2);
            assertEquals(5, fg.plannedMultiFrameCount());
            assertEquals(1, fg.effectiveMultiFrameCount());
            fg.setSwapchainFrameLimit(7, 2);
            assertEquals(5, fg.effectiveMultiFrameCount());
        } finally {
            setting.set(previous);
        }
    }

    @Test
    void windowSystemLimitsBothChoicesAndActualGeneration() throws ReflectiveOperationException {
        RtDlssFg fg = backend(5);
        fg.setSurfaceFrameLimits(2, 3);
        fg.setSwapchainFrameLimit(3, 2);
        assertEquals(1, fg.multiFrameCountMax());
        assertEquals(1, fg.effectiveMultiFrameCount());
        assertTrue(fg.isAvailable());
        fg.setSurfaceFrameLimits(2, 2);
        fg.setSwapchainFrameLimit(2, 2);
        assertFalse(fg.isAvailable());
        assertEquals(0, fg.plannedMultiFrameCount());
        assertEquals(0, fg.effectiveMultiFrameCount());
    }

    @Test
    void runtimeFailureLatchPreservesSupportedStatusForUiRecovery() throws ReflectiveOperationException {
        RtDlssFg fg = backend(5);
        fg.setSurfaceFrameLimits(2, 0);
        fg.setSwapchainFrameLimit(4, 2);
        Field failed = RtDlssFg.class.getDeclaredField("failed");
        failed.setAccessible(true);
        failed.setBoolean(fg, true);

        assertFalse(fg.isAvailable());
        assertTrue(fg.isSupported());
        fg.resetFailureLatch();
        assertTrue(fg.isAvailable());
    }

    @Test
    void pixelMotionScaleNormalizesRenderPixelsToUnitRange() {
        assertEquals(1.0f / 960.0f, RtDlssFg.pixelToNormalizedMotionScale(960), 1.0e-7f);
        assertEquals(1.0f / 540.0f, RtDlssFg.pixelToNormalizedMotionScale(540), 1.0e-7f);
        // A full-screen render-pixel displacement scales to +/-1.0 in DLSS-G's normalized MV space.
        assertEquals(1.0f, 1920.0f * RtDlssFg.pixelToNormalizedMotionScale(1920), 1.0e-6f);
        assertEquals(0.0f, RtDlssFg.pixelToNormalizedMotionScale(0));
        assertEquals(0.0f, RtDlssFg.pixelToNormalizedMotionScale(-16));
    }

    @Test
    void writeMatrixSegmentSerializesLeftMultiplyLayoutAndHandlesNull() {
        try (var arena = java.lang.foreign.Arena.ofConfined()) {
            var seg = arena.allocate(java.lang.foreign.ValueLayout.JAVA_FLOAT, 16);
            assertEquals(java.lang.foreign.MemorySegment.NULL, RtDlssFg.writeMatrixSegment(seg, null));

            var proj = new org.joml.Matrix4f(
                    1, 2, 3, 4,
                    5, 6, 7, 8,
                    9, 10, 11, 12,
                    13, 14, 15, 16);
            assertSame(seg, RtDlssFg.writeMatrixSegment(seg, proj));
            float[] expected = {
                    proj.m00(), proj.m01(), proj.m02(), proj.m03(),
                    proj.m10(), proj.m11(), proj.m12(), proj.m13(),
                    proj.m20(), proj.m21(), proj.m22(), proj.m23(),
                    proj.m30(), proj.m31(), proj.m32(), proj.m33()
            };
            for (int i = 0; i < 16; i++) {
                assertEquals(expected[i], seg.getAtIndex(java.lang.foreign.ValueLayout.JAVA_FLOAT, i));
            }
        }
    }

    private static RtDlssFg backend(int driverMaximum) throws ReflectiveOperationException {
        Constructor<RtDlssFg> constructor = RtDlssFg.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        RtDlssFg fg = constructor.newInstance();
        Field max = RtDlssFg.class.getDeclaredField("multiFrameCountMax");
        max.setAccessible(true);
        max.setInt(fg, driverMaximum);
        Field available = RtDlssFg.class.getDeclaredField("available");
        available.setAccessible(true);
        available.setBoolean(fg, true);
        return fg;
    }
}
