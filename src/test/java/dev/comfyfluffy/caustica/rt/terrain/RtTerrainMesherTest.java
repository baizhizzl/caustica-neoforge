package dev.comfyfluffy.caustica.rt.terrain;

import com.mojang.blaze3d.platform.NativeImage;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class RtTerrainMesherTest {
    private static TextureAtlasSprite stubSprite(String path, int atlasX, int atlasY) {
        NativeImage image = new NativeImage(16, 16, false);
        SpriteContents contents = new SpriteContents(Identifier.withDefaultNamespace(path), new FrameSize(16, 16), image);
        return new TextureAtlasSprite(TextureAtlas.LOCATION_BLOCKS, contents, 256, 256, atlasX, atlasY, 0) {};
    }

    @Test
    void routesVanillaBucketsByResolvedMaterialModel() {
        assertEquals(RtAccel.BUCKET_SOLID, RtTerrainMesher.terrainBucketFor(RtMaterialRegistry.MODEL_OPAQUE, false));
        assertEquals(RtAccel.BUCKET_CUTOUT, RtTerrainMesher.terrainBucketFor(RtMaterialRegistry.MODEL_OPAQUE, true));
        assertEquals(RtAccel.BUCKET_TRANSLUCENT, RtTerrainMesher.terrainBucketFor(RtMaterialRegistry.MODEL_DIELECTRIC, false));
        assertEquals(RtAccel.BUCKET_WATER, RtTerrainMesher.terrainBucketFor(RtMaterialRegistry.MODEL_WATER, false));
    }

    @Test
    void modelOverridesRedirectGeometryToMatchingSbtBucket() {
        // Dielectric and water overrides route into their transmissive shadow/radiance buckets regardless of cutout layer.
        assertEquals(RtAccel.BUCKET_TRANSLUCENT, RtTerrainMesher.terrainBucketFor(RtMaterialRegistry.MODEL_DIELECTRIC, true));
        assertEquals(RtAccel.BUCKET_WATER, RtTerrainMesher.terrainBucketFor(RtMaterialRegistry.MODEL_WATER, true));
        // Translucent layer overridden to opaque uses cutoutLayer=false and routes to BUCKET_SOLID.
        assertEquals(RtAccel.BUCKET_SOLID, RtTerrainMesher.terrainBucketFor(RtMaterialRegistry.MODEL_OPAQUE, false));
    }

    @Test
    void resolvesWaterLavaAndCustomFluidsThroughMatchingSpriteResolvers() {
        try (TextureAtlasSprite waterStill = stubSprite("block/water_still", 0, 0);
             TextureAtlasSprite waterFlow = stubSprite("block/water_flow", 16, 0);
             TextureAtlasSprite lavaStill = stubSprite("block/lava_still", 32, 0);
             TextureAtlasSprite lavaFlow = stubSprite("block/lava_flow", 48, 0);
             TextureAtlasSprite custom = stubSprite("block/mod_fluid", 64, 0)) {
            assertEquals(10, RtTerrainMesher.resolveFluidMaterialId(waterStill, true, false,
                    s -> s == waterStill ? 10 : (s == waterFlow ? 11 : 2),
                    s -> -1, s -> -2));
            assertEquals(11, RtTerrainMesher.resolveFluidMaterialId(waterFlow, true, false,
                    s -> s == waterStill ? 10 : (s == waterFlow ? 11 : 2),
                    s -> -1, s -> -2));
            assertEquals(2, RtTerrainMesher.resolveFluidMaterialId(null, true, false,
                    s -> s == waterStill ? 10 : (s == waterFlow ? 11 : 2),
                    s -> -1, s -> -2));

            assertEquals(20, RtTerrainMesher.resolveFluidMaterialId(lavaStill, false, true,
                    s -> -1,
                    s -> s == lavaStill ? 20 : (s == lavaFlow ? 21 : 3),
                    s -> -2));
            assertEquals(21, RtTerrainMesher.resolveFluidMaterialId(lavaFlow, false, true,
                    s -> -1,
                    s -> s == lavaStill ? 20 : (s == lavaFlow ? 21 : 3),
                    s -> -2));
            assertEquals(3, RtTerrainMesher.resolveFluidMaterialId(null, false, true,
                    s -> -1,
                    s -> s == lavaStill ? 20 : (s == lavaFlow ? 21 : 3),
                    s -> -2));

            assertEquals(30, RtTerrainMesher.resolveFluidMaterialId(custom, false, false,
                    s -> -1, s -> -2, s -> s == custom ? 30 : 0));
        }
    }
}
