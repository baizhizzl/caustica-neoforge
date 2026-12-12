package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.ngx.DlssSettings;

/**
 * Single render-thread batch of extra swapchain images. Only the queued prefix has a present
 * signal. An incomplete acquisition or failed present quarantines this swapchain and its binary
 * semaphore pool until the surface actually destroys it, not merely until FG is toggled again.
 */
final class RtFgBatch {
    private final int[] images = new int[DlssSettings.MAX_GENERATED_FRAMES];
    private final long[] signals = new long[images.length];
    private long swapchain;
    private int acquiring = -1;
    private long unconsumedAcquire;
    private int queued;
    private int presented;
    private boolean recovery;
    private boolean sealed;

    boolean begin(long chain) {
        if (swapchain != 0L || recovery) {
            recovery = true;
            return false;
        }
        swapchain = chain;
        return true;
    }

    void acquired(int image, long semaphore) {
        acquiring = image;
        unconsumedAcquire = semaphore;
    }

    void waitQueued() {
        unconsumedAcquire = 0L;
    }

    long unconsumedAcquire() {
        return unconsumedAcquire;
    }

    void queued(long presentSemaphore) {
        if (acquiring < 0 || unconsumedAcquire != 0L) {
            throw new IllegalStateException("Missing FG image or acquire wait");
        }
        images[queued] = acquiring;
        signals[queued++] = presentSemaphore;
        acquiring = -1;
    }

    boolean canPresent(long chain) {
        return !sealed && presented < queued && chain != 0L && chain == swapchain;
    }

    int image() {
        return images[presented];
    }

    long signal() {
        return signals[presented];
    }

    void presented() {
        presented++;
    }

    void quarantine() {
        recovery = true;
    }

    boolean needsRecovery() {
        return recovery;
    }

    void finish() {
        if (acquiring >= 0 || presented != queued || unconsumedAcquire != 0L) recovery = true;
        if (recovery) sealed = true;
        else retired();
    }

    /** Only after a complete batch, or after all abandoned images and semaphores have retired. */
    void retired() {
        swapchain = 0L;
        acquiring = -1;
        unconsumedAcquire = 0L;
        queued = 0;
        presented = 0;
        recovery = false;
        sealed = false;
    }
}
