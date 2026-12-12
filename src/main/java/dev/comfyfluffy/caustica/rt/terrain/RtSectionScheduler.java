package dev.comfyfluffy.caustica.rt.terrain;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;

import static dev.comfyfluffy.caustica.rt.terrain.RtTerrain.sectionX;
import static dev.comfyfluffy.caustica.rt.terrain.RtTerrain.sectionY;
import static dev.comfyfluffy.caustica.rt.terrain.RtTerrain.sectionZ;

/** Render-thread scratch shared by both dispatch queues. Only ready columns compete for slots. */
final class RtSectionScheduler {
    @FunctionalInterface
    interface Ready {
        boolean test(int x, int z);
    }

    /** Dense iteration and constant-time removal by section key. */
    static final class Queue {
        private final LongArrayList keys = new LongArrayList();
        private final Long2IntOpenHashMap indices = new Long2IntOpenHashMap();

        Queue() {
            indices.defaultReturnValue(-1);
        }

        boolean add(long key) {
            if (indices.putIfAbsent(key, keys.size()) != -1) return false;
            keys.add(key);
            return true;
        }

        void remove(long key) {
            int index = indices.remove(key);
            if (index < 0) return;
            long last = keys.removeLong(keys.size() - 1);
            if (index < keys.size()) {
                keys.set(index, last);
                indices.put(last, index);
            }
        }

        boolean contains(long key) { return indices.containsKey(key); }
        long get(int index) { return keys.getLong(index); }
        int size() { return keys.size(); }
        boolean isEmpty() { return keys.isEmpty(); }

        void clear() {
            keys.clear();
            indices.clear();
        }
    }

    private final Long2ByteOpenHashMap readiness = new Long2ByteOpenHashMap();
    private long[] ranks = new long[0];
    private long[] keys = new long[0];
    private int size;
    private int limit;
    private int pcx, psy, pcz;

    void beginPass(int slots, int pcx, int psy, int pcz) {
        readiness.clear();
        this.pcx = pcx;
        this.psy = psy;
        this.pcz = pcz;
        if (keys.length < slots) {
            ranks = new long[slots];
            keys = new long[slots];
        }
        size = 0;
        limit = slots;
    }

    /** False means this column is blocked and cannot participate in an atomic dirty group. */
    boolean offer(long key, Ready ready) {
        long rank = distanceRank(key, pcx, psy, pcz);
        if (size == limit && (limit == 0 || rank >= ranks[0])) return true;

        // Section keys store Y in the top twelve bits. All heights share a 3x3 neighbourhood.
        long column = key & ((1L << 52) - 1);
        byte state = readiness.get(column);
        if (state == 0) {
            state = (byte) (ready.test(sectionX(key), sectionZ(key)) ? 1 : -1);
            readiness.put(column, state);
        }
        if (state < 0) return false;

        if (size < limit) {
            ranks[size] = rank;
            keys[size] = key;
            siftUp(ranks, keys, size++);
        } else {
            ranks[0] = rank;
            keys[0] = key;
            siftDown(ranks, keys, size, 0);
        }
        return true;
    }

    /** Sort only the selected keys. Remaining slots and readiness carry over to the next queue. */
    int finishQueue() {
        for (int end = size - 1; end > 0; end--) {
            long r = ranks[0]; ranks[0] = ranks[end]; ranks[end] = r;
            long q = keys[0]; keys[0] = keys[end]; keys[end] = q;
            siftDown(ranks, keys, end, 0);
        }
        int count = size;
        limit -= count;
        size = 0;
        return count;
    }

    boolean hasSlots() { return limit > 0; }
    long selected(int i) { return keys[i]; }

    private static long distanceRank(long key, int pcx, int psy, int pcz) {
        int dx = sectionX(key) - pcx;
        int dz = sectionZ(key) - pcz;
        long colDist2 = (long) dx * dx + (long) dz * dz;
        long dy = Math.min(0xFFFF, Math.abs(sectionY(key) - psy));
        return (colDist2 << 16) | dy;
    }

    /** Max-heap sift-up on parallel (rank, key) arrays — worst candidate at the root. */
    private static void siftUp(long[] rank, long[] key, int i) {
        while (i > 0) {
            int parent = (i - 1) >> 1;
            if (rank[parent] >= rank[i]) {
                return;
            }
            long r = rank[parent]; rank[parent] = rank[i]; rank[i] = r;
            long q = key[parent]; key[parent] = key[i]; key[i] = q;
            i = parent;
        }
    }

    private static void siftDown(long[] rank, long[] key, int size, int i) {
        while (true) {
            int left = 2 * i + 1;
            int right = left + 1;
            int big = i;
            if (left < size && rank[left] > rank[big]) {
                big = left;
            }
            if (right < size && rank[right] > rank[big]) {
                big = right;
            }
            if (big == i) {
                return;
            }
            long r = rank[big]; rank[big] = rank[i]; rank[i] = r;
            long q = key[big]; key[big] = key[i]; key[i] = q;
            i = big;
        }
    }
}
