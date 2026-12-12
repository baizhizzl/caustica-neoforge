package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class RtHdrTest {
    @Test
    void pqAlwaysEncodesTheMainTargetWithoutAUsableHdrComposite() {
        assertEquals(RtHdr.PresentPath.EMBED_SDR, RtHdr.presentPath(true, false, false));
        assertEquals(RtHdr.PresentPath.EMBED_SDR, RtHdr.presentPath(true, false, true));
        assertEquals(RtHdr.PresentPath.EMBED_SDR, RtHdr.presentPath(true, true, false));
        assertEquals(RtHdr.PresentPath.HDR_WORLD, RtHdr.presentPath(true, true, true));
        assertEquals(RtHdr.PresentPath.NATIVE_SDR, RtHdr.presentPath(false, true, true));
    }

    private static final float EPSILON = 0.000001f;

    @Test
    void buildsRec2020D65MetadataAtTheSelectedAcesMasteringPeak() {
        RtHdr.MasteringMetadata metadata = RtHdr.masteringMetadata(1000);

        assertChromaticity(metadata.red(), 0.708f, 0.292f);
        assertChromaticity(metadata.green(), 0.170f, 0.797f);
        assertChromaticity(metadata.blue(), 0.131f, 0.046f);
        assertChromaticity(metadata.white(), 0.3127f, 0.3290f);
        assertEquals(1000.0f, metadata.maxLuminance(), EPSILON);
        assertEquals(0.0001f, metadata.minLuminance(), EPSILON);
        assertEquals(1000.0f, metadata.maxContentLightLevel(), EPSILON);
        assertEquals(0.0f, metadata.maxFrameAverageLightLevel(), EPSILON);
    }

    @Test
    void rejectsAnInvalidMasteringPeak() {
        assertThrows(IllegalArgumentException.class, () -> RtHdr.masteringMetadata(0));
    }

    @Test
    void distinguishesHdr10PqFromNonPqExtendedColorSpaces() {
        org.junit.jupiter.api.Assertions.assertTrue(RtHdr.isPqHdrColorSpace(1000104008));
        org.junit.jupiter.api.Assertions.assertTrue(RtHdr.isHdrColorSpace(1000104008));
        // scRGB / HLG / Display-P3 linear are HDR/wide-gamut, NOT SMPTE ST 2084 (PQ)
        org.junit.jupiter.api.Assertions.assertFalse(RtHdr.isPqHdrColorSpace(1000104002));
        org.junit.jupiter.api.Assertions.assertTrue(RtHdr.isHdrColorSpace(1000104002));
        org.junit.jupiter.api.Assertions.assertFalse(RtHdr.isPqHdrColorSpace(1000104010));
        org.junit.jupiter.api.Assertions.assertTrue(RtHdr.isHdrColorSpace(1000104010));
        org.junit.jupiter.api.Assertions.assertFalse(RtHdr.isPqHdrColorSpace(0));
        org.junit.jupiter.api.Assertions.assertFalse(RtHdr.isHdrColorSpace(0));
    }

    private static void assertChromaticity(RtHdr.Chromaticity actual, float x, float y) {
        assertEquals(x, actual.x(), EPSILON);
        assertEquals(y, actual.y(), EPSILON);
    }
}
