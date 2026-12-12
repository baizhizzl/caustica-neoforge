package dev.comfyfluffy.caustica.rt.terrain;

import net.minecraft.world.level.block.BarrierBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FrostedIceBlock;
import net.minecraft.world.level.block.HoneyBlock;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.MangroveRootsBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.TintedGlassBlock;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.WaterloggedTransparentBlock;
import net.minecraft.world.level.block.WeatheringCopperGrateBlock;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtFluidMesherTest {
    @Test
    void occludingModelsAndSolidTranslucentDielectricsOccludeFluidNeighbors() {
        assertTrue(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, true, Block.class));
        assertTrue(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, TransparentBlock.class));
        assertTrue(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, StainedGlassBlock.class));
        assertTrue(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, TintedGlassBlock.class));
        assertTrue(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, IceBlock.class));
        assertTrue(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, FrostedIceBlock.class));
        assertTrue(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, SlimeBlock.class));
        assertTrue(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, HoneyBlock.class));
    }

    @Test
    void cutoutFullCubesAndInvisibleBlocksNeverOccludeFluidNeighbors() {
        assertFalse(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, LeavesBlock.class));
        assertFalse(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, MangroveRootsBlock.class));
        assertFalse(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, WaterloggedTransparentBlock.class));
        assertFalse(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.MODEL, false, WeatheringCopperGrateBlock.class));
        assertFalse(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.INVISIBLE, false, BarrierBlock.class));
        assertFalse(RtFluidMesher.canOccludeFluidNeighbor(RenderShape.INVISIBLE, true, BarrierBlock.class));
    }
}
