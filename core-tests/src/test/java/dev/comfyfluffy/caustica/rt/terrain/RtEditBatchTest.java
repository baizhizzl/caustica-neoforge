package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RtEditBatchTest {
    @Test
    void expandsBordersAcrossZeroAndKeepsFifoAcrossGrowthAndReuse() {
        var batch = new RtEditBatch();
        for (int i = -50; i < 50; i++) batch.add(i * 16, 8, -1, i * 16, 8, -1);
        int[] next = {-50};
        batch.drain((x0, y0, z0, x1, y1, z1) -> {
            assertEquals(next[0] - 1, x0);
            assertEquals(next[0]++, x1);
            assertEquals(0, y0);
            assertEquals(0, y1);
            assertEquals(-1, z0);
            assertEquals(0, z1);
        });
        assertEquals(50, next[0]);
        batch.drain((a,b,c,d,e,f) -> fail("old edit replayed"));
        batch.add(1, 2, 3, 4, 5, 6);
        batch.clear();
        batch.drain((a,b,c,d,e,f) -> fail("old world replayed"));
    }
}
