package dev.comfyfluffy.caustica.rt;

/** Keep the prior phase in the same wrapped time domain as the current periodic spectrum. */
final class RtWaveClock {
    private long previousNanos;
    private boolean valid;
    private float previousPhase;

    float advance(long nanos) {
        float phase = (float) ((nanos % 3_600_000_000_000L) / 1.0e9);
        long elapsed = nanos - previousNanos;
        previousPhase = valid && elapsed >= 0L && elapsed <= 250_000_000L
                ? phase - (float) (elapsed / 1.0e9) : phase;
        valid = true;
        previousNanos = nanos;
        return phase;
    }

    float previousPhase() {
        return previousPhase;
    }

    void reset() {
        valid = false;
    }
}
