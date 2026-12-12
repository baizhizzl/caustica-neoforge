package dev.comfyfluffy.caustica.rt.entity;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Random;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BlockEntityOrderTest {
    private record Candidate(double distance, long key) {}
    private static final Comparator<Candidate> ORDER = Comparator.comparingDouble(Candidate::distance)
            .thenComparingLong(Candidate::key);

    @Test
    void sortedAndHeapScansMatchFullSortIncludingTiesAndRejections() {
        var input = new ArrayList<Candidate>();
        var order = new BlockEntityOrder<>(input, ORDER);
        var random = new Random(927);
        for (int n : new int[]{0, 1, 2, 32, 255, 256, 257, 1024, 4100}) {
            input.clear();
            for (int i = 0; i < n; i++) input.add(new Candidate(random.nextInt(10), (long) i - n / 2));
            var reference = new ArrayList<>(input);
            reference.sort(ORDER);
            for (int budget : new int[]{1, 12, n / 4, n / 4 + 1, n + 1}) {
                for (int every : new int[]{1, 3, n + 1}) {
                    order.begin(budget);
                    int accepted = 0;
                    int scanned = 0;
                    while (accepted < budget) {
                        Candidate next = order.poll();
                        if (next == null) break;
                        assertSame(reference.get(scanned++), next);
                        if (next.key() % every == 0) accepted++;
                    }
                    assertTrue(accepted == budget || scanned == n);
                    if (scanned == n) assertNull(order.poll());
                    // Full recycling requires even unread and rejected candidates exactly once.
                    assertEquals(n, input.size());
                    assertEquals(new HashSet<>(reference), new HashSet<>(input));
                }
            }
        }
    }

    @Test
    void densePrefixAvoidsSortingTheTail() {
        int[] comparisons = {0};
        var input = new ArrayList<Candidate>();
        var random = new Random(57);
        for (int i = 0; i < 8192; i++) input.add(new Candidate(random.nextDouble(), i));
        var order = new BlockEntityOrder<>(input, (a, b) -> {
            comparisons[0]++;
            return ORDER.compare(a, b);
        });
        var original = new ArrayList<>(input);
        order.begin(64);
        for (int i = 0; i < 64; i++) assertNotNull(order.poll());
        // Bottom-up heapify plus 64 removals is linear here, unlike sorting 8192 random values.
        assertTrue(comparisons[0] < input.size() * 3);

        // Rejection-heavy frames should fall back to full sort on the next scan.
        while (order.poll() != null) { /* every renderer rejected */ }
        java.util.Collections.copy(input, original);
        order.begin(64);
        int beforePoll = comparisons[0];
        for (int i = 0; i < 64; i++) assertNotNull(order.poll());
        assertEquals(beforePoll, comparisons[0]);

        // Once the sorted scan consumes only a small prefix, allow the heap path again.
        java.util.Collections.copy(input, original);
        comparisons[0] = 0;
        order.begin(64);
        for (int i = 0; i < 64; i++) assertNotNull(order.poll());
        assertTrue(comparisons[0] < input.size() * 3);
    }

    @Test
    void orderedScanUsesNaturalRunInsteadOfHeapifying() {
        var input = new ArrayList<Candidate>();
        for (int i = 0; i < 4096; i++) input.add(new Candidate(i, i));
        int[] comparisons = {0};
        var order = new BlockEntityOrder<>(input, (a, b) -> {
            comparisons[0]++;
            return ORDER.compare(a, b);
        });
        order.begin(1024);
        for (int i = 0; i < 1024; i++) assertEquals(i, order.poll().key());
        assertTrue(comparisons[0] <= 4096 + 32);
    }
}
