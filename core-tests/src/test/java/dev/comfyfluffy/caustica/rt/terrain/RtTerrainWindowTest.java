package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class RtTerrainWindowTest {
    private record Column(int x, int z) {}
    private static final class State implements RtTerrainWindow.Changes {
        final Set<Column> present = new HashSet<>();
        final Set<Column> rim = new HashSet<>();
        int rebuilds;
        @Override public void beginRebuild() { present.clear(); rebuilds++; }
        @Override public void finishRebuild() {}
        @Override public void enter(int x, int z, int low, int high) { assertTrue(present.add(new Column(x, z))); }
        @Override public void leave(int x, int z, int low, int high) { assertTrue(present.remove(new Column(x, z))); }
        @Override public void invalidateRim(int x, int z, int low, int high) { assertTrue(rim.add(new Column(x, z))); }
    }

    private static Set<Column> square(int x, int z, int radius) {
        var result = new HashSet<Column>();
        for (int i = x - radius; i <= x + radius; i++)
            for (int j = z - radius; j <= z + radius; j++) result.add(new Column(i, j));
        return result;
    }

    @Test
    void signedDiagonalSlidesMatchFullRebuildsAndExactSnapshotEviction() {
        Random rng = new Random(0xCA0571CA);
        var state = new State();
        var window = new RtTerrainWindow(state);
        RtTerrainWindow.Loaded loaded = (a, b) -> Math.floorMod(13 * a + 17 * b, 5) != 0;
        int x = -8, z = 3;
        for (int r : new int[]{1, 3, 8, 16}) {
            window.sync(loaded, x, z, r, -4, 19);
            for (int i = 0; i < 120; i++) {
                int nx = x + rng.nextInt(-r, r + 1), nz = z + rng.nextInt(-r, r + 1);
                var expectedRim = square(x, z, r + 1);
                expectedRim.removeAll(square(nx, nz, r + 1));
                state.rim.clear();
                window.sync(loaded, nx, nz, r, -4, 19);
                assertEquals(expectedRim, state.rim);
                var expected = square(nx, nz, r);
                expected.removeIf(c -> !loaded.test(c.x(), c.z()));
                assertEquals(expected, state.present);
                x = nx;
                z = nz;
            }
        }
        assertEquals(4, state.rebuilds);
    }

    @Test
    void stationaryLoadsContinuousFlightAndTeleportsCannotStrandColumns() {
        var state = new State();
        var window = new RtTerrainWindow(state);
        window.sync((x, z) -> false, 0, 0, 8, -4, 19);
        for (int x = 1; x <= 4; x++) window.sync((cx, cz) -> true, x, 0, 8, -4, 19);
        assertEquals(square(4, 0, 8), state.present);
        window.sync((x, z) -> false, 4, 0, 8, -4, 19);
        assertTrue(state.present.isEmpty());
        window.sync((x, z) -> true, -200, 333, 8, -4, 19);
        assertEquals(square(-200, 333, 8), state.present);
        assertEquals(19, window.clampY(200));
        window.sync((x, z) -> true, -200, 333, 8, -8, 15);
        assertEquals(-8, window.clampY(-64));
        window.clear();
        assertEquals(-64, window.clampY(-64));
        window.sync((x, z) -> false, -200, 333, 8, -8, 15);
        assertTrue(state.present.isEmpty());
        assertEquals(4, state.rebuilds);
    }

    @Test
    void sustainedSlidesRotateOverlapProbesWithoutDuplicatesOrFourthStepSpike() {
        var state = new State();
        var window = new RtTerrainWindow(state);
        window.sync((x, z) -> true, 0, 0, 32, -4, 19);
        for (int step = 1; step <= 12; step++) {
            var probes = new HashSet<Column>();
            state.rim.clear();
            window.sync((x, z) -> {
                assertTrue(probes.add(new Column(x, z)), "double query on a single slide");
                return true;
            }, step, 0, 32, -4, 19);
            assertEquals(65 + 16 * 65, probes.size());
            assertEquals(67, state.rim.size());
            assertEquals(65 * 65, state.present.size());
        }
    }

    @Test
    void clipsEditsToSnapshotHaloAndPollsAcrossDirectionReversals() {
        var state = new State();
        var window = new RtTerrainWindow(state);
        window.sync((x, z) -> false, -1, 2, 1, 0, 0);
        var edits = new RtEditBatch();
        edits.add(-500, -500, -500, 500, 500, 500);
        int[] count = {0};
        window.drainEdits(edits, 1000, (x,y,z,a,b) -> {
            assertTrue(x >= -3 && x <= 1 && z >= 0 && z <= 4 && y >= -1 && y <= 1);
            count[0]++;
        });
        assertEquals(5 * 5 * 3, count[0]);
        for (int cx : new int[]{0, -1, 0, -1}) {
            state.rim.clear();
            window.sync((x,z) -> true, cx, 2, 1, 0, 0);
        }
        assertEquals(square(-1, 2, 1), state.present);
    }
}
