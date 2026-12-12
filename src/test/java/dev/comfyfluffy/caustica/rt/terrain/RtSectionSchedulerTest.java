package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import static dev.comfyfluffy.caustica.rt.terrain.RtTerrain.sectionKey;
import static org.junit.jupiter.api.Assertions.*;

final class RtSectionSchedulerTest {
    @Test
    void blockedNearColumnsCannotStarveReadyWork() {
        RtSectionScheduler scheduler = new RtSectionScheduler();
        int[] probes = {0};
        RtSectionScheduler.Ready ready = (x, z) -> {
            probes[0]++;
            return x == 4;
        };
        scheduler.beginPass(32, 0, 0, 0);
        for (int x : new int[]{-1, 0, 1, 4}) {
            for (int y = -4; y < 20; y++) {
                scheduler.offer(sectionKey(x, y, 0), ready);
            }
        }
        assertEquals(24, scheduler.finishQueue());
        assertEquals(4, probes[0]);
        int distance = 0;
        for (int i = 0; i < 24; i++) {
            long key = scheduler.selected(i);
            assertEquals(4, RtTerrain.sectionX(key));
            int dy = Math.abs(RtTerrain.sectionY(key));
            assertTrue(dy >= distance);
            distance = dy;
        }
        scheduler.offer(sectionKey(-1, -5, 0), ready);
        assertEquals(0, scheduler.finishQueue());
        assertEquals(4, probes[0]);
        scheduler.beginPass(1, 0, 0, 0);
        scheduler.offer(sectionKey(-1, -5, 0), (x, z) -> true);
        assertEquals(1, scheduler.finishQueue());
    }

    @Test
    void rebuildsConsumeSlotsBeforeNearestMissingSections() {
        RtSectionScheduler scheduler = new RtSectionScheduler();
        RtSectionScheduler.Ready ready = (x, z) -> true;
        scheduler.beginPass(3, 3, -1, -4);
        scheduler.offer(sectionKey(9, 2, 9), ready);
        assertEquals(1, scheduler.finishQueue());
        for (int x = 10; x >= 3; x--) scheduler.offer(sectionKey(x, 9, -4), ready);
        scheduler.offer(sectionKey(3, -2, -4), ready);
        assertEquals(2, scheduler.finishQueue());
        assertEquals(sectionKey(3, -2, -4), scheduler.selected(0));
        assertEquals(sectionKey(3, 9, -4), scheduler.selected(1));
    }

    @Test
    void evictionAndRequeueKeepEachSectionExactlyOnce() {
        var queue = new RtSectionScheduler.Queue();
        queue.add(0);
        queue.add(-1);
        queue.add(2);
        queue.remove(-1);
        assertEquals(2, queue.get(1));
        assertFalse(queue.add(2));
        assertTrue(queue.add(-1));
        queue.remove(2);
        queue.remove(-1);
        assertEquals(1, queue.size());
        assertTrue(queue.contains(0));
        queue.clear();
        assertTrue(queue.add(0));
    }
}
