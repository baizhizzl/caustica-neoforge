package dev.comfyfluffy.caustica.rt.terrain;

import java.util.Arrays;

/**
 * Producers append six section bounds under the terrain lock. The consumer clips each event
 * to a single snapshot window, then walks it in bounded slices, preserving FIFO across slices.
 * Empty/outside events cost one unit as well, so a long list of misses cannot stall a tick.
 */
final class RtEditBatch {
    @FunctionalInterface
    interface Visitor {
        void section(int x, int y, int z, boolean first, boolean last);
    }

    private static final int STRIDE = 6;
    private int[] bounds = new int[16 * STRIDE];
    private int end;
    private int read;
    private boolean partial;
    private int x, y, z, startY, startZ, endX, endY, endZ;

    void add(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (end == bounds.length) bounds = Arrays.copyOf(bounds, bounds.length * 2);
        bounds[end++] = (int) (((long) minX - 1) >> 4);
        bounds[end++] = (int) (((long) minY - 1) >> 4);
        bounds[end++] = (int) (((long) minZ - 1) >> 4);
        bounds[end++] = (int) (((long) maxX + 1) >> 4);
        bounds[end++] = (int) (((long) maxY + 1) >> 4);
        bounds[end++] = (int) (((long) maxZ + 1) >> 4);
    }

    boolean pending() {
        return read < end;
    }

    void drain(int budget, int minX, int minY, int minZ, int maxX, int maxY, int maxZ, Visitor visitor) {
        while (budget-- > 0 && pending()) {
            if (!partial) {
                x = Math.max(bounds[read], minX);
                y = startY = Math.max(bounds[read + 1], minY);
                z = startZ = Math.max(bounds[read + 2], minZ);
                endX = Math.min(bounds[read + 3], maxX);
                endY = Math.min(bounds[read + 4], maxY);
                endZ = Math.min(bounds[read + 5], maxZ);
                if (x > endX || y > endY || z > endZ) {
                    read += STRIDE;
                    continue;
                }
            }
            boolean last = x == endX && y == endY && z == endZ;
            visitor.section(x, y, z, !partial, last);
            partial = !last;
            if (last) {
                read += STRIDE;
            } else if (++z > endZ) {
                z = startZ;
                if (++y > endY) {
                    y = startY;
                    x++;
                }
            }
        }
        if (!pending()) clear();
    }

    void clear() {
        end = read = 0;
        partial = false;
        if (bounds.length > 8192 * STRIDE) bounds = new int[16 * STRIDE];
    }
}
