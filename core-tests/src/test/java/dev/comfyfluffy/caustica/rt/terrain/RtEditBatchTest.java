package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;
import java.util.HashSet;
import static org.junit.jupiter.api.Assertions.*;

final class RtEditBatchTest {
    @Test
    void expandsBordersAcrossZeroAndKeepsFifoAcrossGrowthAndReuse() {
        var batch = new RtEditBatch();
        for (int i = -50; i < 50; i++) batch.add(i * 16, 8, -1, i * 16, 8, -1);
        int[] count = {0};
        while (batch.pending()) {
            int prior = count[0];
            batch.drain(7, -100, -10, -100, 100, 10, 100, (x, y, z, first, last) -> {
                int n = count[0]++;
                assertEquals(n / 4 - 51 + (n % 4) / 2, x);
                assertEquals(0, y);
                assertEquals(n % 2 - 1, z);
                assertEquals(n % 4 == 0, first);
                assertEquals(n % 4 == 3, last);
            });
            assertTrue(count[0] - prior <= 7);
        }
        assertEquals(400, count[0]);
        batch.add(1, 2, 3, 4, 5, 6);
        batch.clear();
        assertFalse(batch.pending());
    }

    @Test
    void clipsBeforeExpansionAndPreservesOneEventAcrossSlices() {
        var batch = new RtEditBatch();
        batch.add(10000, -64, 10000, 11023, 319, 11023);
        batch.add(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
                Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
        batch.drain(1, -2,-2,-2,2,2,2, (x,y,z,a,b) -> fail("expanded a distant edit"));
        var seen = new HashSet<Integer>();
        while (batch.pending()) {
            int prior = seen.size();
            batch.drain(9, -2,-2,-2,2,2,2, (x,y,z,first,last) -> {
                assertEquals(seen.isEmpty(), first);
                assertTrue(seen.add(x * 25 + y * 5 + z));
                assertEquals(seen.size() == 125, last);
            });
            assertTrue(seen.size() - prior <= 9);
        }
        assertEquals(125, seen.size());
    }

    @Test
    void clearingPartiallyConsumedBoxDropsCursorAsWellAsBounds() {
        var batch = new RtEditBatch();
        batch.add(-100, -100, -100, 100, 100, 100);
        batch.drain(1, -2,-2,-2,2,2,2, (x,y,z,a,b) -> assertFalse(b));
        batch.clear();
        batch.add(4, 4, 4, 4, 4, 4);
        batch.drain(1, -2,-2,-2,2,2,2, (x,y,z,a,b) -> assertTrue(a && b && x == 0 && y == 0 && z == 0));
        assertFalse(batch.pending());
    }
}
