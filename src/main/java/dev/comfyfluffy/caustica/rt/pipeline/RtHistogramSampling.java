package dev.comfyfluffy.caustica.rt.pipeline;

/** One dispatch lattice and a common fixed-point weight scale for all three histograms. */
record RtHistogramSampling(int stride, int sampleWidth, int sampleHeight, int fullWeight) {
    private static final long UINT_MAX = 0xffff_ffffL;

    static RtHistogramSampling plan(int width, int height, int requested) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Empty exposure image");
        int stride = Math.max(requested, 1);
        while (true) {
            int columns = Math.ceilDiv(width, stride);
            int rows = Math.ceilDiv(height, stride);
            long samples = (long) columns * rows;
            // Even if every sampled pixel contributes to one bin, its uint must not wrap.
            // Preserve coverage unless even one fixed-point unit per sample cannot fit.
            if (samples <= UINT_MAX) {
                int fullWeight = (int) Math.min(256L, UINT_MAX / samples);
                return new RtHistogramSampling(stride, columns, rows, fullWeight);
            }
            stride++;
        }
    }
}
