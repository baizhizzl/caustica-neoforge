package dev.comfyfluffy.caustica.rt.entity;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class EntityGeometryChecksTest {
    @Test
    void malformedCoordinatesNeverProduceFittedInstancesOrConsumePoolSlots() {
        float[] ref = {1,0,2,4,3,1,-2,1,3,0,2,-2};
        var pool = new EntityTransforms(1);
        var first = pool.translation(0,0,0);
        pool.reset();
        for (float invalid : new float[]{Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY}) {
            float[] anim = ref.clone();
            anim[4] = invalid;
            assertFalse(EntityGeometryChecks.positions(anim, 0, anim.length));
            assertTrue(EntityGeometryChecks.positions(anim, 0, 3));
            assertNull(pool.fitYaw(ref, anim, 4, 0,0,0));
            assertNull(pool.fitYaw(anim, ref, 4, 0,0,0));
            assertNull(pool.fitYaw(ref, ref, 4, 0,invalid,0));
        }
        assertSame(first, pool.translation(1,2,3));
    }

    @Test
    void blockIdentityAndStateMustBothMatch() {
        Object chest = new Object(), state = new Object();
        assertTrue(EntityGeometryChecks.sameBlock(chest, chest, state, state));
        assertFalse(EntityGeometryChecks.sameBlock(chest, new Object(), state, state));
        assertFalse(EntityGeometryChecks.sameBlock(chest, chest, state, new Object()));
    }

    @Test
    void equalCountsDoNotImplyPairableGeometry() {
        int[] idx = {0,1,2,0,2,3,9};
        float[] uv = {0f,0f,1f,0f,1f,1f,0f,1f,9f};
        long hash = EntityGeometryChecks.topology(idx, 6, uv, 8);
        idx[6] = 2;
        uv[8] = 42f;
        assertEquals(hash, EntityGeometryChecks.topology(idx, 6, uv, 8));
        idx[1] = 3;
        assertNotEquals(hash, EntityGeometryChecks.topology(idx, 6, uv, 8));
        idx[1] = 1;
        uv[2] = 0.5f;
        assertNotEquals(hash, EntityGeometryChecks.topology(idx, 6, uv, 8));
    }
}
