package dev.comfyfluffy.caustica.rt;

/**
 * Immutable recording decisions. Guides are requested even while RR warms up; only
 * a ready RR feature is allowed to jitter the camera. Exactly one pass owns display output.
 */
record RtFramePlan(int debugView, boolean reconstruct, boolean writeHdr, float bloomStrength,
                   int guideFlags) {
    private static final int SPECULAR = 1 << 5;
    private static final int TRANSMISSION = 1 << 6;

    static RtFramePlan create(int debugView, boolean rrEnabled, boolean rrReady,
                              boolean frameGeneration, boolean autoExposure, boolean hdrEnabled,
                              float bloomStrength) {
        boolean debug = debugView != 0;
        boolean spec = rrEnabled || debug;
        boolean transmission = spec || frameGeneration || autoExposure;
        int flags = (spec ? SPECULAR : 0) | (transmission ? TRANSMISSION : 0);
        return new RtFramePlan(debugView, rrEnabled && rrReady, hdrEnabled && !debug,
                debug ? 0f : bloomStrength, flags);
    }

    boolean debug() {
        return debugView != 0;
    }
}
