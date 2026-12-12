package dev.comfyfluffy.caustica.rt.terrain;

import java.util.ArrayDeque;
import java.util.function.Consumer;

/**
 * A permit follows a snapshot through worker, GPU and completion queue. Cancelling a key
 * revokes publication, never ownership. A successful drain transfers ownership to residency
 * or an atomic group (which can be larger than the queue); stale native results release their
 * permits only after destruction. World detachment and completion enqueue share one lock.
 */
final class RtBuildQueue<T> {
    private final ArrayDeque<T> ready = new ArrayDeque<>();
    private volatile long epoch;
    private int admitted;
    private boolean nextMissing;

    static final class Ticket {
        private final RtBuildQueue<?> owner;
        private final long epoch;
        private volatile boolean cancelled;
        private boolean completed;
        private boolean released;

        private Ticket(RtBuildQueue<?> owner) {
            this.owner = owner;
            epoch = owner.epoch;
        }

        boolean current() {
            return !cancelled && epoch == owner.epoch;
        }

        void cancel() {
            cancelled = true;
        }

        void release() {
            synchronized (owner) {
                if (released) throw new IllegalStateException("Terrain build permit released twice");
                released = true;
                cancelled = true;
                owner.admitted--;
            }
        }

        /** Keep the permit until the executor actually runs the retirement callback. */
        void retire(Runnable destroy) {
            try {
                destroy.run();
            } finally {
                release();
            }
        }
    }

    synchronized int available(int cap) {
        return Math.max(0, cap - admitted);
    }

    synchronized Ticket acquire(int cap) {
        if (admitted >= cap) return null;
        Ticket ticket = new Ticket(this);
        admitted++;
        return ticket;
    }

    /** False means that the caller, not the render thread, must retire this detached result. */
    synchronized boolean complete(Ticket ticket, T result) {
        if (ticket.owner != this || ticket.completed || ticket.released) {
            throw new IllegalStateException("Invalid or duplicate terrain completion");
        }
        ticket.completed = true;
        if (ticket.epoch != epoch) return false;
        ready.addLast(result);
        return true;
    }

    synchronized void detach() {
        epoch++;
        nextMissing = false;
    }

    synchronized boolean isEmpty() {
        return ready.isEmpty();
    }

    synchronized T poll() {
        return ready.pollFirst();
    }

    /** Charge every result, including discarded work. Never hold the lock across GPU calls. */
    void drain(int limit, Consumer<T> consume) {
        for (int i = 0; i < limit; i++) {
            T result = poll();
            if (result == null) break;
            consume.accept(result);
        }
    }

    /** Both queues get first choice in alternating contested passes, even with a single slot. */
    boolean missingFirst(boolean hasRebuilds, boolean hasMissing) {
        if (!hasRebuilds || !hasMissing) return hasMissing;
        boolean first = nextMissing;
        nextMissing = !first;
        return first;
    }
}
