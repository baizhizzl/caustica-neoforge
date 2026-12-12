package dev.comfyfluffy.caustica.rt.pipeline;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RtHistogramSamplingTest {
    @Test
    void preservesUserStrideUntilAFullWeightBinCouldWrap() {
        assertEquals(1, RtHistogramSampling.stride(4096, 4095, 1));
        assertEquals(2, RtHistogramSampling.stride(4096, 4096, 1));
        assertEquals(2, RtHistogramSampling.stride(7680, 4320, 2));
        assertEquals(2, RtHistogramSampling.stride(7680, 4320, 1));
        assertEquals(4, RtHistogramSampling.stride(1920, 1080, 4));
        assertEquals(1, RtHistogramSampling.stride(1, 1, 0));
    }

    @Test
    void picksSmallestSafeStrideWithBothAxesRoundedUp() {
        for (int w : new int[]{1, 4095, 4097, 8192, 16383, 32768, 65536}) {
            for (int h : new int[]{13, 4095, 4096, 8191, 16387, 65536}) {
                int s = RtHistogramSampling.stride(w, h, 1);
                assertTrue(weight(w, h, s) <= 0xffff_ffffL);
                if (s > 1) assertTrue(weight(w, h, s - 1) > 0xffff_ffffL);
            }
        }
    }

    private static long weight(int w, int h, int s) {
        return ((w + s - 1L) / s) * ((h + s - 1L) / s) * 256L;
    }
}
