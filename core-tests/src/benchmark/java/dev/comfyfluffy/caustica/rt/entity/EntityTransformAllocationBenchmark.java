package dev.comfyfluffy.caustica.rt.entity;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Locale;

/** Escaping translation matrices only, not renderer throughput or in-game FPS. */
public final class EntityTransformAllocationBenchmark {
    private static final int INSTANCES = 256;
    private static final int FRAMES = 4096;
    private static final float[][] PUBLISHED = new float[INSTANCES][];

    private EntityTransformAllocationBenchmark() {}

    public static void main(String[] args) {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean)
                || !bean.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Per-thread allocation counters required");
        }
        bean.setThreadAllocatedMemoryEnabled(true);
        EntityTransforms pool = new EntityTransforms(INSTANCES);
        run(null);
        run(pool);
        for (int i = 0; i < 3; i++) {
            measure(bean, null);
            measure(bean, pool);
        }
    }

    private static void measure(ThreadMXBean bean, EntityTransforms pool) {
        long id = Thread.currentThread().threadId();
        long start = bean.getThreadAllocatedBytes(id);
        run(pool);
        long bytes = bean.getThreadAllocatedBytes(id) - start;
        System.out.printf(Locale.ROOT, "%s: %d matrices, %.2f allocated bytes/matrix%n",
                pool == null ? "fresh" : "retired slot", INSTANCES * FRAMES,
                (double) bytes / (INSTANCES * FRAMES));
    }

    private static void run(EntityTransforms pool) {
        for (int frame = 0; frame < FRAMES; frame++) {
            if (pool != null) pool.reset();
            for (int i = 0; i < INSTANCES; i++) {
                PUBLISHED[i] = pool == null
                        ? new float[]{1, 0, 0, i, 0, 1, 0, frame, 0, 0, 1, -i}
                        : pool.translation(i, frame, -i);
            }
        }
    }
}
