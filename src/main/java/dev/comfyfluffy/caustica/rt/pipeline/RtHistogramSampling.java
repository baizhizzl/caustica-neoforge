package dev.comfyfluffy.caustica.rt.pipeline;

/** Dispatch and the shader must agree on the number and position of meter samples. */
final class RtHistogramSampling {
    private RtHistogramSampling() {}

    // exposure_hist/main.comp.slang adds round(weight * 256) to one uint bin.
    // Assume a uniform image at maximum weight: no single bin or total may wrap.
    private static final long MAX_SAMPLES = 0xffff_ffffL / 256L;

    static int stride(int width, int height, int requested) {
        int stride = Math.max(requested, 1);
        while ((long) Math.ceilDiv(width, stride) * Math.ceilDiv(height, stride) > MAX_SAMPLES) {
            stride++;
        }
        return stride;
    }
}
