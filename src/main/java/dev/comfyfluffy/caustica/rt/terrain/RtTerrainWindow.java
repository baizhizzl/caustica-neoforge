package dev.comfyfluffy.caustica.rt.terrain;

/**
 * A toroidal occupancy plane for the current (2r+1)² chunk window. Every world coordinate
 * keeps the same slot as the window slides, including across zero. Evict the entire departing
 * strip before writing new slots: a newly exposed column aliases precisely a departing column.
 * No Minecraft or GPU state is retained. The owner supplies operations on section residency.
 */
final class RtTerrainWindow {
    @FunctionalInterface
    interface Loaded {
        boolean test(int x, int z);
    }

    interface Changes {
        void beginRebuild();
        void finishRebuild();
        void invalidateRim(int x, int z, int loY, int hiY);
        void enter(int x, int z, int loY, int hiY);
        void leave(int x, int z, int loY, int hiY);
    }

    private final Changes changes;
    private boolean[] occupied = new boolean[0];
    private int pollPhase;
    private int centerX, centerZ, radius, side, loY, hiY;

    RtTerrainWindow(Changes changes) {
        this.changes = changes;
    }

    void clear() {
        side = 0; // The next sync overwrites every slot before reading any of them.
    }

    int clampY(int y) {
        return side == 0 ? y : Math.max(loY, Math.min(hiY, y));
    }

    void sync(Loaded loaded, int x, int z, int r, int low, int high) {
        if (side == 0 || radius != r || loY != low || hiY != high
                || Math.abs(x - centerX) > r || Math.abs(z - centerZ) > r) {
            pollPhase = 0;
            changes.beginRebuild();
            radius = r;
            side = r * 2 + 1;
            loY = low;
            hiY = high;
            if (occupied.length != side * side) occupied = new boolean[side * side];
            for (int cx = x - r; cx <= x + r; cx++) {
                for (int cz = z - r; cz <= z + r; cz++) {
                    arrive(loaded, cx, cz);
                }
            }
            changes.finishRebuild();
        } else if (x != centerX || z != centerZ) {
            // The snapshot cache includes the tessellator's extra one-column neighbourhood.
            difference(centerX, centerZ, x, z, r + 1, changes::invalidateRim);
            difference(centerX, centerZ, x, z, r, this::depart);
            difference(x, z, centerX, centerZ, r, (cx, cz, a, b) -> arrive(loaded, cx, cz));
            // Poll a stable quarter of the overlapping world rows per slide. Every column
            // that stays in the window is revisited within four slides, regardless of direction.
            poll(loaded, Math.max(x, centerX) - r, Math.max(z, centerZ) - r,
                    Math.min(x, centerX) + r, Math.min(z, centerZ) + r, 4);
            pollPhase = (pollPhase + 1) & 3;
        } else {
            pollPhase = 0;
            poll(loaded, x - r, z - r, x + r, z + r, 1);
        }
        centerX = x;
        centerZ = z;
    }

    /** Include the one-section tessellation halo, not just columns with resident geometry. */
    void drainEdits(RtEditBatch batch, int budget, RtEditBatch.Visitor visitor) {
        if (side == 0) return;
        int rim = radius + 1;
        batch.drain(budget, centerX - rim, loY - 1, centerZ - rim,
                centerX + rim, hiY + 1, centerZ + rim, visitor);
    }

    private void poll(Loaded loaded, int x0, int z0, int x1, int z1, int step) {
        int first = x0 + Math.floorMod(pollPhase - x0, step);
        int start = Math.floorMod(z0, side);
        for (int cx = first; cx <= x1; cx += step) {
            int row = Math.floorMod(cx, side) * side;
            int col = start;
            for (int cz = z0; cz <= z1; cz++) {
                int i = row + col;
                boolean now = loaded.test(cx, cz);
                if (now != occupied[i]) {
                    occupied[i] = now;
                    if (now) changes.enter(cx, cz, loY, hiY);
                    else changes.leave(cx, cz, loY, hiY);
                }
                if (++col == side) col = 0;
            }
        }
    }

    private int slot(int x, int z) {
        return Math.floorMod(x, side) * side + Math.floorMod(z, side);
    }

    private void arrive(Loaded loaded, int x, int z) {
        boolean now = loaded.test(x, z);
        occupied[slot(x, z)] = now;
        if (now) changes.enter(x, z, loY, hiY);
    }

    private void depart(int x, int z, int low, int high) {
        if (occupied[slot(x, z)]) changes.leave(x, z, low, high);
    }

    @FunctionalInterface
    private interface Visit {
        void at(int x, int z, int loY, int hiY);
    }

    /** First square minus second. Emit whole X strips and only the remaining Z strips. */
    private void difference(int ax, int az, int bx, int bz, int r, Visit visit) {
        int left = Math.max(ax - r, bx - r);
        int right = Math.min(ax + r, bx + r);
        for (int x = ax - r; x <= ax + r; x++) {
            if (x < left || x > right) {
                for (int z = az - r; z <= az + r; z++) visit.at(x, z, loY, hiY);
            } else if (az < bz) {
                for (int z = az - r; z < bz - r; z++) visit.at(x, z, loY, hiY);
            } else {
                for (int z = bz + r + 1; z <= az + r; z++) visit.at(x, z, loY, hiY);
            }
        }
    }
}
