package dev.comfyfluffy.caustica.rt.entity;

/** Checks shared by capture, history matching and rigid fitting. Only active array prefixes count. */
final class EntityGeometryChecks {
    private EntityGeometryChecks() {}

    static boolean finite(float x, float y, float z) {
        return Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z);
    }

    static boolean positions(float[] data, int start, int end) {
        for (int i = start; i < end; i++) {
            if (!Float.isFinite(data[i])) return false;
        }
        return true;
    }

    static boolean sameBlock(Object previous, Object current, Object priorState, Object state) {
        return previous == current && priorState == state;
    }

    /** A model swap or a reordered stream of quads can preserve both vertex and triangle counts. */
    static long topology(int[] indices, int count, float[] uv, int uvCount) {
        long hash = (1469598103934665603L ^ count) * 1099511628211L;
        for (int i = 0; i < count; i++) hash = (hash ^ indices[i]) * 1099511628211L;
        hash = (hash ^ uvCount) * 1099511628211L;
        for (int i = 0; i < uvCount; i++) hash = (hash ^ Float.floatToRawIntBits(uv[i])) * 1099511628211L;
        return hash;
    }
}
