package dev.comfyfluffy.caustica.rt;

/** Render-thread ownership of the last scene image and DLSS-G's temporal input pair. */
final class RtFrameContinuity {
    private Object world;
    private long frame;
    private boolean debug;
    private boolean generated;
    private boolean reset = true;

    void beginFrame() {
        // The real frame advances motion history even if no surface, interpolation or present
        // was available. Never pair its vectors with an older DLSS-G input.
        if (!generated) reset = true;
        generated = false;
        world = null;
    }

    void invalidate() {
        world = null;
        generated = false;
        reset = true;
    }

    void publish(Object level, long serial, boolean debugView) {
        world = level;
        frame = serial;
        debug = debugView;
        if (debug) reset = true;
    }

    boolean canCapture(Object level, long serial) {
        return level != null && world == level && serial == frame;
    }

    boolean canGenerate(Object level, long serial) {
        return !debug && canCapture(level, serial);
    }

    boolean resetNeeded() {
        return reset;
    }

    void resetGeneration() {
        reset = true;
        generated = false;
    }

    void generatedBatch() {
        generated = true;
        reset = false;
    }
}
