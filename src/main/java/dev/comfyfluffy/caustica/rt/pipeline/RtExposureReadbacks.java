package dev.comfyfluffy.caustica.rt.pipeline;

import java.util.Arrays;

/**
 * Timeline values for copies accepted in the current exposure epoch. A reset forgets the
 * data, not GPU ownership: the caller still awaits the write slot's independent last-use token.
 */
final class RtExposureReadbacks {
    private final long[] copies;
    private long consumed;
    private int last = -1;

    RtExposureReadbacks(int count) {
        copies = new long[count];
    }

    void reset() {
        Arrays.fill(copies, 0L);
        consumed = 0L;
        last = -1;
    }

    void published(int slot, long value) {
        copies[slot] = value;
        last = slot;
    }

    /** The exact last rendered frame. Only read its buffer after the graphics queue has drained. */
    int lastPublished() {
        return last;
    }

    /** Pick the newest completed copy without waiting or moving backwards. */
    int takeCompleted(long completed) {
        int selected = -1;
        for (int i = 0; i < copies.length; i++) {
            if (copies[i] > consumed && copies[i] <= completed) {
                consumed = copies[i];
                selected = i;
            }
        }
        return selected;
    }
}
