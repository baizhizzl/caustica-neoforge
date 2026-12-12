package dev.comfyfluffy.caustica.rt.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EntityTransformsTest {
    private static final float[] REF = {
            1, 0, 2,  4, 3, 1,  -2, 1, 3,  0, 2, -2
    };

    @Test
    void nonFiniteFitsNeverCheckOutAMatrix() {
        EntityTransforms pool = new EntityTransforms(1);
        float[] slot = pool.translation(1, 2, 3);
        pool.reset();
        for (float invalid : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            for (int i = 0; i < REF.length; i++) {
                float[] bad = REF.clone();
                bad[i] = invalid;
                assertNull(pool.fitYaw(REF, bad, 4, 0, 0, 0));
                assertNull(pool.fitYaw(bad, REF, 4, 0, 0, 0));
            }
            assertThrows(IllegalArgumentException.class, () -> pool.translation(invalid, 0, 0));
            assertNull(pool.fitYaw(REF, REF, 4, invalid, 0, 0));
            assertNull(pool.fitYaw(REF, REF, 4, 0, invalid, 0));
            assertNull(pool.fitYaw(REF, REF, 4, 0, 0, invalid));
        }
        float[] origin = {0, 0, 0};
        float[] far = {Float.MAX_VALUE, 0, 0};
        assertNull(pool.fitYaw(origin, far, 1, Float.MAX_VALUE, 0, 0));
        assertArrayEquals(translation(1, 2, 3), slot);
        assertSame(slot, pool.fitYaw(REF, REF, 4, 0, 0, 0));
    }

    @Test
    void instancesStayIndependentUntilTheirOwnSlotResets() {
        EntityTransforms current = new EntityTransforms(1);
        EntityTransforms other = new EntityTransforms(1);
        float[] first = current.translation(1, 2, 3);
        float[] second = current.translation(4, 5, 6);
        float[] inFlight = other.translation(7, 8, 9);
        assertNotSame(first, second);
        assertNotSame(first, inFlight);
        assertArrayEquals(translation(1, 2, 3), first);
        current.reset();
        assertSame(first, current.translation(10, 11, 12));
        assertSame(second, current.translation(13, 14, 15));
        assertArrayEquals(translation(7, 8, 9), inFlight);
    }

    @Test
    void fitsYawAndAddsTheRebasedAnchorExactlyOnce() {
        EntityTransforms pool = new EntityTransforms(0);
        // (x,y,z) -> (z+2,y-3,-x+4); a spare vertex in each capture must not affect the fit.
        float[] cur = {4, -3, 3,  3, 0, 0,  5, -2, 6,  0, -1, 4,  400, 500, 600};
        float[] ref = java.util.Arrays.copyOf(REF, cur.length);
        float[] m = pool.fitYaw(ref, cur, 4, 5, -7, 10);
        assertNotNull(m);
        assertArrayEquals(new float[]{0, 0, 1, 7, 0, 1, 0, -10, -1, 0, 0, 14}, m, 1e-6f);
        pool.reset();
        assertSame(m, pool.translation(-1, 0, 0));
        assertArrayEquals(translation(-1, 0, 0), m);
    }

    @Test
    void rejectedFitConsumesNoSlotAndLeavesPublishedInstancesUntouched() {
        EntityTransforms pool = new EntityTransforms(2);
        float[] first = pool.translation(0, 0, 0);
        float[] second = pool.translation(0, 0, 0);
        pool.reset();
        assertSame(first, pool.translation(1, 2, 3));
        float[] deformed = REF.clone();
        deformed[4] += 0.25f;
        assertNull(pool.fitYaw(REF, deformed, 4, 8, 9, 10));
        assertNull(pool.fitYaw(REF, REF, 0, 8, 9, 10));
        assertSame(second, pool.translation(4, 5, 6));
        assertArrayEquals(translation(1, 2, 3), first);
    }

    @Test
    void fittedTransformsMatchPosedVerticesAcrossRotations() {
        EntityTransforms pool = new EntityTransforms(1);
        for (int degrees = -180; degrees <= 180; degrees += 5) {
            float c = (float) Math.cos(Math.toRadians(degrees));
            float s = (float) Math.sin(Math.toRadians(degrees));
            float[] cur = new float[REF.length];
            for (int i = 0; i < REF.length; i += 3) {
                cur[i] = c * REF[i] + s * REF[i + 2] + 0.5f;
                cur[i + 1] = REF[i + 1] - 1.5f;
                cur[i + 2] = -s * REF[i] + c * REF[i + 2] + 0.25f;
            }
            float[] m = pool.fitYaw(REF, cur, REF.length / 3, -5, 8, -12);
            assertNotNull(m);
            for (int i = 0; i < REF.length; i += 3) {
                assertEquals(cur[i] - 5, m[0] * REF[i] + m[2] * REF[i + 2] + m[3], 4e-6f);
                assertEquals(cur[i + 1] + 8, m[5] * REF[i + 1] + m[7], 4e-6f);
                assertEquals(cur[i + 2] - 12, m[8] * REF[i] + m[10] * REF[i + 2] + m[11], 4e-6f);
            }
            pool.reset();
        }
    }

    private static float[] translation(float x, float y, float z) {
        return new float[]{1, 0, 0, x, 0, 1, 0, y, 0, 0, 1, z};
    }
}
