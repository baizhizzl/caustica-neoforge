package dev.comfyfluffy.caustica.rt.entity;

import java.util.ArrayList;

/**
 * Row-major 3x4 TLAS transforms owned by one frame-list slot. Matrices escape into instance
 * records: each checkout remains distinct until the slot's graphics completion permits reset.
 */
final class EntityTransforms {
    // Max per-axis residual (blocks) for a capture to count as a rigid transform of the reference mesh.
    // Well below a texel (1/16 block) and DLSS-RR jitter; float pose math noise is ~1e-5.
    private static final float RIGID_FIT_EPS = 2.0e-3f;

    private final ArrayList<float[]> matrices;
    private int cursor;

    EntityTransforms(int initialCapacity) {
        matrices = new ArrayList<>(initialCapacity);
    }

    void reset() {
        cursor = 0;
    }

    private float[] next() {
        if (cursor == matrices.size()) {
            matrices.add(new float[12]);
        }
        return matrices.get(cursor++);
    }

    static boolean finitePosition(float x, float y, float z) {
        return Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z);
    }

    float[] translation(float x, float y, float z) {
        if (!finitePosition(x, y, z)) throw new IllegalArgumentException("Non-finite TLAS translation");
        float[] m = next();
        m[0] = 1f; m[1] = 0f; m[2] = 0f; m[3] = x;
        m[4] = 0f; m[5] = 1f; m[6] = 0f; m[7] = y;
        m[8] = 0f; m[9] = 0f; m[10] = 1f; m[11] = z;
        return m;
    }

    /**
     * Fit {@code cur ≈ R_yaw·ref + t} in entity-local space. Exact local equality is handled before this
     * method; this slower centroid/yaw fit covers dropped-item spin and minecarts. Pitch/roll and skeletal
     * deformation take the full path.
     */
    float[] fitYaw(float[] ref, float[] cur, int vc, float x, float y, float z) {
        if (vc <= 0) {
            return null;
        }
        // Centroid-align, then the least-squares rotation angle about Y for
        // x' = x·cos + z·sin, z' = −x·sin + z·cos is atan2(Σ(cx·rz − cz·rx), Σ(cx·rx + cz·rz)).
        float crx = 0f, cry = 0f, crz = 0f, ccx = 0f, ccy = 0f, ccz = 0f;
        for (int i = 0; i < vc; i++) {
            crx += ref[i * 3];
            cry += ref[i * 3 + 1];
            crz += ref[i * 3 + 2];
            ccx += cur[i * 3];
            ccy += cur[i * 3 + 1];
            ccz += cur[i * 3 + 2];
        }
        float inv = 1f / vc;
        crx *= inv; cry *= inv; crz *= inv;
        ccx *= inv; ccy *= inv; ccz *= inv;
        double a = 0.0, b = 0.0;
        for (int i = 0; i < vc; i++) {
            float rx = ref[i * 3] - crx, rz = ref[i * 3 + 2] - crz;
            float cx = cur[i * 3] - ccx, cz = cur[i * 3 + 2] - ccz;
            a += (double) cx * rx + (double) cz * rz;
            b += (double) cx * rz - (double) cz * rx;
        }
        double angle = Math.atan2(b, a);
        float cos = (float) Math.cos(angle);
        float sin = (float) Math.sin(angle);
        for (int i = 0; i < vc; i++) {
            float rx = ref[i * 3] - crx, ry = ref[i * 3 + 1] - cry, rz = ref[i * 3 + 2] - crz;
            float ex = (rx * cos + rz * sin) - (cur[i * 3] - ccx);
            float ey = ry - (cur[i * 3 + 1] - ccy);
            float ez = (-rx * sin + rz * cos) - (cur[i * 3 + 2] - ccz);
            // Require each residual to be within tolerance so that NaN also rejects the fit.
            if (!(Math.abs(ex) <= RIGID_FIT_EPS && Math.abs(ey) <= RIGID_FIT_EPS
                    && Math.abs(ez) <= RIGID_FIT_EPS)) {
                return null;
            }
        }
        // p_out = R·(p − cr) + cc  ⇒  t = cc − R·cr.
        float rcx = crx * cos + crz * sin;
        float rcz = -crx * sin + crz * cos;
        float tx = (ccx - rcx) + x;
        float ty = (ccy - cry) + y;
        float tz = (ccz - rcz) + z;
        if (!finitePosition(tx, ty, tz)) return null;
        float[] m = next();
        m[0] = cos;  m[1] = 0f; m[2] = sin; m[3] = tx;
        m[4] = 0f;   m[5] = 1f; m[6] = 0f;  m[7] = ty;
        m[8] = -sin; m[9] = 0f; m[10] = cos; m[11] = tz;
        return m;
    }
}
