package dev.comfyfluffy.caustica.rt.terrain;

import java.util.Arrays;

/**
 * FIFO of section bounds. Producers only publish six ints under the terrain lock, never a
 * potentially large cuboid of keys. Ownership swaps at drain; expansion runs on the render thread.
 * Preserve edit order: even a one-section edit may cancel a previously formed atomic group.
 */
final class RtEditBatch {
    @FunctionalInterface
    interface Consumer {
        void accept(int x0, int y0, int z0, int x1, int y1, int z1);
    }

    private static final int STRIDE = 6;
    private int[] bounds = new int[16 * STRIDE];
    private int end;

    void add(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (end == bounds.length) bounds = Arrays.copyOf(bounds, bounds.length * 2);
        bounds[end++] = (minX - 1) >> 4;
        bounds[end++] = (minY - 1) >> 4;
        bounds[end++] = (minZ - 1) >> 4;
        bounds[end++] = (maxX + 1) >> 4;
        bounds[end++] = (maxY + 1) >> 4;
        bounds[end++] = (maxZ + 1) >> 4;
    }

    void drain(Consumer consumer) {
        try {
            for (int i = 0; i < end; i += STRIDE) {
                consumer.accept(bounds[i], bounds[i + 1], bounds[i + 2],
                        bounds[i + 3], bounds[i + 4], bounds[i + 5]);
            }
        } finally {
            clear();
        }
    }

    void clear() {
        end = 0;
    }
}
