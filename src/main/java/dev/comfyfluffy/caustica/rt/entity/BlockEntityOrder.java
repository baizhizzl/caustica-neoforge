package dev.comfyfluffy.caustica.rt.entity;

import java.util.ArrayList;
import java.util.Comparator;

/**
 * Nearest-first preparation without sorting a dense scan's entire tail. Candidates rejected by
 * extraction or the rebuild budget do not consume a slot, so a fixed top-k would drop visible
 * geometry. The heap retains every unread candidate and puts consumed items at the end, keeping
 * each object in the list exactly once for recycling next frame. Small scans use the JDK sort.
 */
final class BlockEntityOrder<T> {
    private final ArrayList<T> candidates;
    private final Comparator<? super T> order;
    private boolean heap;
    private int scanSize;
    private int remaining;

    BlockEntityOrder(ArrayList<T> candidates, Comparator<? super T> order) {
        this.candidates = candidates;
        this.order = order;
    }

    void begin(int budget) {
        // A cold cache or many culled renderers can force an almost complete walk even with
        // a small budget. Prefer TimSort next frame until the consumed prefix shrinks again.
        int previousReads = scanSize - remaining;
        scanSize = remaining = candidates.size();
        heap = scanSize >= 256 && Math.max(previousReads, budget) <= scanSize / 4
                && !longNaturalRun();
        if (heap) {
            for (int i = remaining / 2 - 1; i >= 0; i--) {
                siftDown(i, candidates.get(i));
            }
        } else if (remaining > 1) {
            candidates.sort(order);
        }
    }

    /** TimSort already consumes ordered runs in linear time. Stop probing at the first reversal. */
    private boolean longNaturalRun() {
        boolean descending = order.compare(candidates.get(0), candidates.get(1)) > 0;
        for (int i = 2; i < 32; i++) {
            if ((order.compare(candidates.get(i - 1), candidates.get(i)) > 0) != descending) return false;
        }
        return true;
    }

    /** Null when exhausted. The caller must not modify the list between begin and the last poll. */
    T poll() {
        if (remaining == 0) return null;
        if (!heap) return candidates.get(candidates.size() - remaining--);
        T first = candidates.get(0);
        T last = candidates.set(--remaining, first);
        if (remaining > 0) siftDown(0, last);
        return first;
    }

    private void siftDown(int index, T value) {
        while (index < remaining / 2) {
            int child = index * 2 + 1;
            if (child + 1 < remaining && order.compare(candidates.get(child + 1), candidates.get(child)) < 0) {
                child++;
            }
            T next = candidates.get(child);
            if (order.compare(value, next) <= 0) break;
            candidates.set(index, next);
            index = child;
        }
        candidates.set(index, value);
    }
}
