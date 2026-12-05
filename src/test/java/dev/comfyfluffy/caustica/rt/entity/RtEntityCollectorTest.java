package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

final class RtEntityCollectorTest {
    @Test
    void orderViewsBindRankWithoutLeakingAcrossSkippedSubmissionsOrReusedHandles() {
        RtEntityCollector collector = new RtEntityCollector();
        RtEntityCapture capture = new RtEntityCapture();
        collector.begin(capture, false);

        assertSame(collector, collector.order(0));
        assertEquals(0, RtEntityCollector.orderOf(collector));

        OrderedSubmitNodeCollector rank2 = collector.order(2);
        assertNotSame(collector, rank2);
        assertSame(rank2, collector.order(2));
        assertEquals(2, RtEntityCollector.orderOf(rank2));

        // Skipped submissions on an ordered view neither mutate the view's rank nor leak to the root collector.
        PoseStack pose = new PoseStack();
        rank2.submitShadow(pose, 0.5f, List.of());
        rank2.submitFlame(pose, null, null);
        rank2.submitNameTag(pose, null, 0, null, false, 0, null);
        rank2.submitBreakingBlockModel(pose, List.of(), 0, false);

        assertEquals(2, RtEntityCollector.orderOf(rank2));
        assertEquals(0, RtEntityCollector.orderOf(collector));

        // Orders outside the cached small-integer range still preserve their exact rank.
        OrderedSubmitNodeCollector rank20 = collector.order(20);
        OrderedSubmitNodeCollector negRank = collector.order(-1);
        assertEquals(20, RtEntityCollector.orderOf(rank20));
        assertEquals(-1, RtEntityCollector.orderOf(negRank));
        assertEquals(0, RtEntityCollector.orderOf(collector));
    }
}
