package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class RtSectionSnapshotsTest {
    @Test
    void mapsInBounds3x3x3SectionCoordsToDistinctIndices() {
        boolean[] seen = new boolean[27];
        for (int dz = 0; dz < 3; dz++) {
            for (int dy = 0; dy < 3; dy++) {
                for (int dx = 0; dx < 3; dx++) {
                    int idx = RtSectionSnapshots.Region.sectionIndex(dx, dy, dz);
                    assertEquals(dx + dy * 3 + dz * 9, idx);
                    seen[idx] = true;
                }
            }
        }
        for (boolean present : seen) {
            assertEquals(true, present);
        }
    }

    @Test
    void rejectsOutOfBoundsAndAliasingSectionCoords() {
        // Without per-axis bounds checks, (-1, 1, 0) and (3, 0, 0) alias into [0, 26].
        assertEquals(-1, RtSectionSnapshots.Region.sectionIndex(-1, 1, 0));
        assertEquals(-1, RtSectionSnapshots.Region.sectionIndex(3, 0, 0));
        assertEquals(-1, RtSectionSnapshots.Region.sectionIndex(0, -1, 1));
        assertEquals(-1, RtSectionSnapshots.Region.sectionIndex(0, 3, 0));
        assertEquals(-1, RtSectionSnapshots.Region.sectionIndex(0, 0, -1));
        assertEquals(-1, RtSectionSnapshots.Region.sectionIndex(0, 0, 3));
    }
}
