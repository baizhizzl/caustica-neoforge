package dev.comfyfluffy.caustica.rt.overlay;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RtNameTagOrderTest {
    @Test
    void preservesSubmissionOrderAndCoalescesAdjacentIdenticalPages() {
        var batch = new RtNameTagFeature.OrderedVertexBatch<Object>();
        Object backgroundPage = new Object();
        Object asciiPage = new Object();
        Object unicodePage = new Object();

        // Tag 1: background box (6 verts), two ASCII glyphs (12 verts), one Unicode glyph (6 verts).
        batch.selectKey(backgroundPage);
        addQuad(batch, 0x40000000);
        batch.selectKey(asciiPage);
        addQuad(batch, 0xFFFFFFFF);
        batch.selectKey(asciiPage);
        addQuad(batch, 0xFFFFFFFF);
        batch.selectKey(unicodePage);
        addQuad(batch, 0xFFFFFFFF);

        // Tag 2: background box (6 verts), one ASCII glyph (6 verts).
        batch.selectKey(backgroundPage);
        addQuad(batch, 0x40000000);
        batch.selectKey(asciiPage);
        addQuad(batch, 0xFFFFFFFF);

        assertEquals(36, batch.totalVertices());
        assertEquals(5, batch.runs.size());

        assertRun(batch.runs.get(0), backgroundPage, 0, 6);
        assertRun(batch.runs.get(1), asciiPage, 6, 12);
        assertRun(batch.runs.get(2), unicodePage, 18, 6);
        assertRun(batch.runs.get(3), backgroundPage, 24, 6);
        assertRun(batch.runs.get(4), asciiPage, 30, 6);
    }

    @Test
    void splitsDistinctObjectsEvenWhenEqualByValue() {
        var batch = new RtNameTagFeature.OrderedVertexBatch<String>();
        String pageA = new String("atlas");
        String pageB = new String("atlas");

        batch.selectKey(pageA);
        addQuad(batch, 0xFFFFFFFF);
        batch.selectKey(pageB);
        addQuad(batch, 0xFFFFFFFF);

        assertEquals(2, batch.runs.size());
        assertRun(batch.runs.get(0), pageA, 0, 6);
        assertRun(batch.runs.get(1), pageB, 6, 6);
    }

    private static void addQuad(RtNameTagFeature.OrderedVertexBatch<?> batch, int color) {
        for (int i = 0; i < 6; i++) {
            batch.addVertex(i, i, 0.0f, 0.0f, 0.0f, color);
        }
    }

    private static <K> void assertRun(RtNameTagFeature.OrderedVertexBatch.Run<K> run,
                                      K expectedKey, int expectedFirst, int expectedCount) {
        assertSame(expectedKey, run.key);
        assertEquals(expectedFirst, run.firstVertex);
        assertEquals(expectedCount, run.vertexCount);
    }
}
