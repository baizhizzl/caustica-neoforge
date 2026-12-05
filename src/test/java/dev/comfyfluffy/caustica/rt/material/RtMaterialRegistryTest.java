package dev.comfyfluffy.caustica.rt.material;

import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import dev.comfyfluffy.caustica.rt.gen.MaterialHeaderData;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.util.IdentityHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

final class RtMaterialRegistryTest {
    private static TextureAtlasSprite stubSprite(String path, int atlasX, int atlasY) {
        NativeImage image = new NativeImage(16, 16, false);
        SpriteContents contents = new SpriteContents(Identifier.withDefaultNamespace(path), new FrameSize(16, 16), image);
        return new TextureAtlasSprite(TextureAtlas.LOCATION_BLOCKS, contents, 256, 256, atlasX, atlasY, 0) {};
    }

    @Test
    void alphaWeightedAverageIgnoresTransparentBlackPixels() {
        // 85 transparent black pixels + 15 opaque white pixels (clear-glass texture layout).
        float[] average = RtMaterialRegistry.alphaWeightedAverage(15.0, 15.0, 15.0, 15.0, 100);
        assertEquals(1.0f, average[0], 1.0e-6f);
        assertEquals(1.0f, average[1], 1.0e-6f);
        assertEquals(1.0f, average[2], 1.0e-6f);
        assertEquals(0.15f, average[3], 1.0e-6f);
    }

    @Test
    void alphaWeightedAveragePreservesStainedChromaticityAndHandlesFullTransparency() {
        // 2 pixels: red (1.0, 0.2, 0.1) at alpha 0.5 and alpha 1.0 -> total alpha 1.5.
        float[] stained = RtMaterialRegistry.alphaWeightedAverage(
                1.0 * 1.5, 0.2 * 1.5, 0.1 * 1.5, 1.5, 2);
        assertEquals(1.0f, stained[0], 1.0e-6f);
        assertEquals(0.2f, stained[1], 1.0e-6f);
        assertEquals(0.1f, stained[2], 1.0e-6f);
        assertEquals(0.75f, stained[3], 1.0e-6f);

        float[] empty = RtMaterialRegistry.alphaWeightedAverage(0.0, 0.0, 0.0, 0.0, 16);
        assertEquals(1.0f, empty[0], 1.0e-6f);
        assertEquals(1.0f, empty[1], 1.0e-6f);
        assertEquals(1.0f, empty[2], 1.0e-6f);
        assertEquals(0.0f, empty[3], 1.0e-6f);
    }

    @Test
    void entityEmissiveDescHonorsEmissionStrengthOverrideWithoutLabPbr() {
        RtMaterialDesc base = new RtMaterialDesc(RtMaterialRegistry.MODEL_OPAQUE,
                RtMaterialDesc.Source.OVERRIDE, 0, 0.4f, 0.0f, 1.0f, 0.0f,
                RtMaterialDesc.EmissionSource.NONE, 0.0f, RtMaterialDesc.EmissionSummary.NONE);

        RtMaterialDesc withOverride = RtMaterialRegistry.compileEntityEmissiveDesc(base, 6000.0f);
        assertEquals(RtMaterialDesc.EmissionSource.STATE_UNIFORM, withOverride.emissionSource());
        assertEquals(6000.0f, withOverride.emissionStrength(), 1.0e-5f);
        assertEquals(0.4f, withOverride.roughness(), 1.0e-5f);

        RtMaterialDesc withoutOverride = RtMaterialRegistry.compileEntityEmissiveDesc(base, null);
        assertEquals(RtMaterialDesc.EmissionSource.STATE_UNIFORM, withoutOverride.emissionSource());
        assertEquals(RtMaterialRegistry.defaultEmissionLuminanceCdM2(), withoutOverride.emissionStrength(), 1.0e-5f);
    }

    @Test
    void fluidSingletonsPreserveVanillaDefaultsAndHonorOverridesAndLabPbr() {
        RtMaterialDesc vanillaWater = RtMaterialRegistry.compileFluidSingletonDesc(
                RtMaterialRegistry.MODEL_WATER, RtMaterials.Profile.WATER, false, 0,
                RtMaterialDesc.EmissionSummary.NONE, null);
        assertEquals(RtMaterialRegistry.MODEL_WATER, vanillaWater.model());
        assertEquals(RtMaterialDesc.Source.NEUTRAL, vanillaWater.source());
        assertEquals(RtDielectrics.WATER_IOR, vanillaWater.ior(), 1.0e-6f);
        assertEquals(1.0f, vanillaWater.transmission(), 1.0e-6f);
        assertEquals(RtMaterialDesc.EmissionSource.NONE, vanillaWater.emissionSource());

        RtMaterialDesc vanillaLava = RtMaterialRegistry.compileFluidSingletonDesc(
                RtMaterialRegistry.MODEL_OPAQUE, RtMaterials.Profile.LAVA, true, 0,
                RtMaterialDesc.EmissionSummary.NONE, null);
        assertEquals(RtMaterialRegistry.MODEL_OPAQUE, vanillaLava.model());
        assertEquals(RtMaterialDesc.Source.NEUTRAL, vanillaLava.source());
        assertEquals(RtMaterialDesc.EmissionSource.STATE_UNIFORM, vanillaLava.emissionSource());
        assertEquals(RtMaterialRegistry.defaultEmissionLuminanceCdM2(), vanillaLava.emissionStrength(), 1.0e-5f);

        var lavaOverride = RtMaterialOverrides.parse(JsonParser.parseString("""
                {"format":2,"match":{"sprite":"minecraft:block/lava_still"},
                "base":{"roughness":0.25},"emission":{"strength_cd_m2":2500.0}}
                """).getAsJsonObject(), Identifier.parse("test:materials/lava.json"));
        RtMaterialDesc overriddenLava = RtMaterialRegistry.compileFluidSingletonDesc(
                RtMaterialRegistry.MODEL_OPAQUE, RtMaterials.Profile.LAVA, true, 0,
                RtMaterialDesc.EmissionSummary.NONE, lavaOverride);
        assertEquals(RtMaterialDesc.Source.OVERRIDE, overriddenLava.source());
        assertEquals(0.25f, overriddenLava.roughness(), 1.0e-5f);
        assertEquals(2500.0f, overriddenLava.emissionStrength(), 1.0e-5f);

        RtMaterialDesc.EmissionSummary labSummary = new RtMaterialDesc.EmissionSummary(0.9f, 0.4f, 0.1f, 0.5f, 0.8f);
        RtMaterialDesc labLava = RtMaterialRegistry.compileFluidSingletonDesc(
                RtMaterialRegistry.MODEL_OPAQUE, RtMaterials.Profile.LAVA, true,
                RtMaterialRegistry.FEATURE_SPEC | RtMaterialRegistry.FEATURE_NORMAL,
                labSummary, null);
        assertEquals(RtMaterialDesc.Source.LAB_PBR, labLava.source());
        assertEquals(RtMaterialDesc.EmissionSource.LAB_PBR, labLava.emissionSource());
        assertEquals(labSummary, labLava.emissionSummary());
    }

    @Test
    void fluidSnapshotResolvesDistinctStillAndFlowSpritesAndFallbackKeepsFullAtlasAlbedoUv() {
        try (TextureAtlasSprite waterStill = stubSprite("block/water_still", 0, 0);
             TextureAtlasSprite waterFlow = stubSprite("block/water_flow", 16, 0);
             TextureAtlasSprite lavaStill = stubSprite("block/lava_still", 32, 0);
             TextureAtlasSprite lavaFlow = stubSprite("block/lava_flow", 48, 0);
             TextureAtlasSprite unknown = stubSprite("block/stone", 64, 0)) {
            Map<TextureAtlasSprite, Integer> waterIds = new IdentityHashMap<>();
            waterIds.put(waterStill, 10);
            waterIds.put(waterFlow, 11);
            Map<TextureAtlasSprite, Integer> lavaIds = new IdentityHashMap<>();
            lavaIds.put(lavaStill, 20);
            lavaIds.put(lavaFlow, 21);

            RtMaterialRegistry.Snapshot snap = RtMaterialRegistry.Snapshot.forFluidTest(2, 3, waterIds, lavaIds);
            assertEquals(10, snap.resolveWater(waterStill));
            assertEquals(11, snap.resolveWater(waterFlow));
            assertEquals(2, snap.resolveWater(unknown));
            assertEquals(2, snap.resolveWater(null));

            assertEquals(20, snap.resolveLava(lavaStill));
            assertEquals(21, snap.resolveLava(lavaFlow));
            assertEquals(3, snap.resolveLava(unknown));
            assertEquals(3, snap.resolveLava(null));

            // Fallback waterId/lavaId entries carry full-atlas (0,0,1,1) albedoUv so unresolved fluid UVs do not clamp.
            RtBlockMaterials.Entry fallbackEntry = new RtBlockMaterials.Entry(
                    0, 0, 0, 0.0f, 0.0f, 1.0f, 1.0f, 0.0f, 0.0f, 1.0f, 1.0f,
                    RtMaterialDesc.EmissionSummary.NONE, null);
            RtMaterialDesc lavaDesc = RtMaterialRegistry.compileFluidSingletonDesc(
                    RtMaterialRegistry.MODEL_OPAQUE, RtMaterials.Profile.LAVA, true, 0,
                    RtMaterialDesc.EmissionSummary.NONE, null);
            MaterialHeaderData fallbackHeader = RtMaterialRegistry.header(lavaDesc, new float[]{1f, 1f, 1f, 1f},
                    fallbackEntry, fallbackEntry.albedoU(), fallbackEntry.albedoV(),
                    fallbackEntry.albedoInvDu(), fallbackEntry.albedoInvDv());
            assertEquals(0.0f, fallbackHeader.albedoUv().x(), 1.0e-6f);
            assertEquals(0.0f, fallbackHeader.albedoUv().y(), 1.0e-6f);
            assertEquals(1.0f, fallbackHeader.albedoUv().z(), 1.0e-6f);
            assertEquals(1.0f, fallbackHeader.albedoUv().w(), 1.0e-6f);

            // Per-sprite lava_still and lava_flow headers bind their own distinct tile rects.
            MaterialHeaderData stillHeader = RtMaterialRegistry.header(lavaDesc, new float[]{1f, 1f, 1f, 1f},
                    fallbackEntry, lavaStill.getU0(), lavaStill.getV0(),
                    RtBlockMaterials.inverseExtent(lavaStill.getU1() - lavaStill.getU0()),
                    RtBlockMaterials.inverseExtent(lavaStill.getV1() - lavaStill.getV0()));
            MaterialHeaderData flowHeader = RtMaterialRegistry.header(lavaDesc, new float[]{1f, 1f, 1f, 1f},
                    fallbackEntry, lavaFlow.getU0(), lavaFlow.getV0(),
                    RtBlockMaterials.inverseExtent(lavaFlow.getU1() - lavaFlow.getU0()),
                    RtBlockMaterials.inverseExtent(lavaFlow.getV1() - lavaFlow.getV0()));
            assertNotEquals(stillHeader.albedoUv().x(), flowHeader.albedoUv().x());
            assertEquals(16.0f, stillHeader.albedoUv().z(), 1.0e-5f);
            assertEquals(16.0f, flowHeader.albedoUv().z(), 1.0e-5f);
        }
    }
}
