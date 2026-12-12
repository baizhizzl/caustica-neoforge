package dev.comfyfluffy.caustica.rt.pipeline;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RtHistogramSamplingTest {
    @Test
    void reducesWeightPrecisionBeforeChangingSamplingCoverage() {
        assertEquals(256, RtHistogramSampling.plan(4096, 4095, 1).fullWeight());
        assertEquals(new RtHistogramSampling(1, 4096, 4096, 255), RtHistogramSampling.plan(4096, 4096, 1));
        assertEquals(new RtHistogramSampling(1, 7680, 4320, 129), RtHistogramSampling.plan(7680, 4320, 1));
        assertEquals(new RtHistogramSampling(2, 3840, 2160, 256), RtHistogramSampling.plan(7680, 4320, 2));
        assertEquals(4, RtHistogramSampling.plan(1920, 1080, 4).stride());
        assertEquals(1, RtHistogramSampling.plan(1, 1, 0).stride());
        assertThrows(IllegalArgumentException.class, () -> RtHistogramSampling.plan(0, 1, 1));
    }

    @Test
    void onePixelCheckerboardKeepsBothBinsUnderTranslation() {
        RtHistogramSampling p = RtHistogramSampling.plan(4096, 4096, 1);
        // At full centre weight, a one-pixel phase change exchanges the two bins.
        // On an even-only lattice (every other row and column) one would be empty.
        long[] bins = new long[2];
        for (int y = 0; y < p.sampleHeight(); y++) {
            for (int x = 0; x < p.sampleWidth(); x++) {
                bins[((x + y) * p.stride()) & 1] += p.fullWeight();
            }
        }
        assertEquals(4096L * 4096 / 2 * p.fullWeight(), bins[0]);
        assertEquals(bins[0], bins[1]);
    }

    @Test
    void fullWeightFitsAnUnsignedBinWithBothAxesRoundedUp() {
        for (int w : new int[]{1, 4095, 4097, 8192, 16383, 32768, 65536}) {
            for (int h : new int[]{13, 4095, 4096, 8191, 16387, 65536}) {
                for (int requested : new int[]{1, 2, 3, 8}) {
                    RtHistogramSampling p = RtHistogramSampling.plan(w, h, requested);
                    assertTrue(p.stride() >= requested);
                    assertEquals(Math.ceilDiv(w, p.stride()), p.sampleWidth());
                    assertEquals(Math.ceilDiv(h, p.stride()), p.sampleHeight());
                    long count = (long) p.sampleWidth() * p.sampleHeight();
                    assertTrue(p.fullWeight() >= 1 && p.fullWeight() <= 256);
                    assertTrue(count * p.fullWeight() <= 0xffff_ffffL);
                    assertTrue(p.fullWeight() == 256 || count * (p.fullWeight() + 1) > 0xffff_ffffL);
                    if (p.stride() > requested) {
                        int prev = p.stride() - 1;
                        assertTrue((long) Math.ceilDiv(w, prev) * Math.ceilDiv(h, prev) > 0xffff_ffffL);
                    }
                }
            }
        }
    }
}
