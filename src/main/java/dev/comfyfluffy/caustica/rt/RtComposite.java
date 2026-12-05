package dev.comfyfluffy.caustica.rt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.client.CausticaJitter;
import dev.comfyfluffy.caustica.mixin.CommandEncoderAccessor;
import dev.comfyfluffy.caustica.rt.gen.WorldPushConstantsData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.BreakEntry;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.DynamicLight;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float2;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float3;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Int4;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.MoonPhase;
import net.minecraft.world.level.material.FluidState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.light.RtDynamicLights;
import dev.comfyfluffy.caustica.rt.entity.RtEntityTextures;
import dev.comfyfluffy.caustica.rt.material.RtBlockMaterials;
import dev.comfyfluffy.caustica.rt.material.RtEmissionSemantics;
import dev.comfyfluffy.caustica.rt.material.RtMaterialOverrides;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import dev.comfyfluffy.caustica.rt.pipeline.RtDebugPresentPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtBloomPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtSkyLut;
import dev.comfyfluffy.caustica.rt.pipeline.RtLightPresampling;
import dev.comfyfluffy.caustica.rt.pipeline.RtLightSamplePool;
import dev.comfyfluffy.caustica.rt.pipeline.RtDisplayPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssRr;
import dev.comfyfluffy.caustica.rt.overlay.RtWorldOverlay;
import dev.comfyfluffy.caustica.rt.pipeline.RtHdrCompositePipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtSdrPresentPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtExposure;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtToneLut;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.util.Objects;

/**
 * On-screen composite. Each frame, ray-trace into a render-res storage image (+ guide buffers), use
 * DLSS Ray Reconstruction to denoise and upscale it to display res, write that into a storage-capable
 * copy of the world color, and copy the result back to the world target at the
 * end-of-world seam. Gated by {@code -Dcaustica.rt=true}.
 *
 * <p>The path tracer and its guide buffers run at the configured render scale of display res with a per-frame
 * sub-pixel camera jitter; DLSS-RR ({@link RtDlssRr}) reconstructs the display-res image. With RR
 * disabled the trace runs at 1:1 and a linear blit stands in for the upscale (a raw, noisy reference).
 *
 * <p>Traces the extracted {@link RtTerrain} with perspective camera rays (camera matrices captured
 * each frame via {@link #captureFrame}); writes nothing until terrain is available.
 * Pipelines/SBT/descriptors are built once; sized images rebuilt on resize.
 */
public final class RtComposite {
    public static final RtComposite INSTANCE = new RtComposite();

    public static boolean enabled() {
        return CausticaConfig.Rt.ENABLED.value();
    }

    // WorldPushData and its serializer are generated from Slang's reflected Std430DataLayout. Java never
    // owns or calculates a shader byte offset, struct size, array stride, or fixed-array capacity.
    private static final int WORLD_PUSH_SIZE = WorldPushData.BYTE_SIZE;
    // Real inline push constants (fast constant-bank reads), separate from the WorldPush BDA ring above.
    // Hot addresses/frameIndex avoid unnecessary global-memory dereferences; WorldPushConstantsData is
    // generated from the same Slang module and owns this second ABI as well; debug views run in a
    // downstream compute pass.
    private static final long PATH_RECORD_BYTES = 48L;
    private static int debugView() {
        return CausticaConfig.Rt.Composite.DEBUG_VIEW.value();
    }

    private static int spp() {
        return CausticaConfig.Rt.Composite.SPP.value();
    }

    private static int maxBounces() {
        return CausticaConfig.Rt.Composite.MAX_BOUNCES.value();
    }

    private static boolean waterWaves() {
        return CausticaConfig.Rt.Composite.WATER_WAVES.value();
    }

    private static final int WATER_ANCHOR_MASK = 4095;
    // The versioned look package owns every photometric anchor and the sky geometry. Its sun illuminance is the
    // photometric solar constant at the top of the atmosphere; the shader's transmittance LUT brings that
    // to ~117,000 lux under a zenith sun and reddens/dims it through sunset, and because sky.rmiss tints
    // the visible disc from the same LUT, the light on terrain and the sky's sunset are one number.
    //
    // The raygen stages consume it as ILLUMINANCE at normal incidence (lux) — the NEE term is brdf·E·ndl with no
    // solid-angle factor, and the diffuse BRDF's 1/π turns 100,000 lux into
    // 31,800 cd/m² white / 5,730 cd/m² 18%-grey noon surface. It is therefore independent of the sky
    // package's angular radii, which only jitter the shadow ray and so only set penumbra softness.
    private static final RtLookPackage LOOK = RtLookPackage.current();
    private static final Identifier SUN_ID = Identifier.withDefaultNamespace("sun");
    private static final Identifier[] MOON_IDS = createMoonIds();
    // Sign of the sub-pixel jitter as reported to DLSS-RR + applied to the primary ray, mirroring the
    // validated DLSS-SR convention (Vulkan flipped clip space wants Y negated).
    private static float jitterSignX() {
        return CausticaConfig.Rt.Composite.JITTER_SIGN_X.value();
    }

    private static float jitterSignY() {
        return CausticaConfig.Rt.Composite.JITTER_SIGN_Y.value();
    }

    // Monotonic per-composite frame counter used for cache eviction, shader sampling, and diagnostics.
    private static volatile long frameCounter;

    public static long frameCounter() {
        return frameCounter;
    }

    private RtPipeline worldPipeline;
    // True between Minecraft starting a resource reload and onResourceLoadFinished / recovery abort.
    // While set, the world pipeline is torn down so descriptors do not retain old atlas/entity textures,
    // and RT defers rebuilding until the new resource pack finishes uploading.
    private volatile boolean reloadInProgress;
    private int bindlessTextureCapacity;
    // True after the LabPBR atlases have been resolved/bound for the currently alive world pipeline.
    private boolean materialBindingsReady;
    // Set when a new material epoch is published so one composite frame returns to vanilla while RtTerrain
    // clears old-epoch geometry before tracing resumes.
    private boolean materialEpochTraceGate;
    // World push data lives in a host-visible BDA ring; only the slot address and a small hot subset are
    // pushed inline (the full generated structure exceeds NVIDIA's 256-byte push-constant ceiling).
    // Exact graphics completion guards host writes; ring depth only avoids routine waits.
    private static final int PUSH_RING = 6;
    private PushSlot[] pushRing;
    private int pushSlot;
    private RtDisplayPipeline displayPipeline;
    private RtBloomPipeline bloomPipeline;
    private RtLightPresampling lightPresampling;
    // Atmosphere LUTs (transmittance + multiple scattering + this frame's sky view). Device-lifetime; the
    // two static tables are baked on the first frame that records the pass.
    private RtSkyLut skyLut;
    private RtDebugPresentPipeline debugPresentPipeline;
    private RtToneLut sdrToneLut;
    private RtToneLut hdrToneLut;
    private RtToneLut lookLut;
    private int loadedHdrLutNits = -1;
    private RtImage output;
    // Packed primary -> indirect continuations. Pass A is fixed at one sample and owns two records per
    // render pixel (base + optional transmission); Pass B resamples them at the configured SPP.
    private RtBuffer continuationQueue;
    private RtImage displayImage;
    // Bloom pyramid, finest first: level 0 is half display resolution and each level halves again. The
    // display mapper reads level 0, which the upsample sweep leaves holding the sum of every band.
    private RtImage[] bloomLevels = new RtImage[0];
    // Parallel PQ-encoded ([0,1], ST.2084) HDR display image. Written alongside displayImage when HDR is
    // enabled. When the PQ swapchain is active, the combined UI overlay is composited over this image, then
    // this image is blitted straight to the swapchain.
    private RtImage hdrDisplayImage;
    // Set true after this frame's display dispatch wrote hdrDisplayImage (HDR enabled + RT ran); gates the
    // HDR present blit so a frame where RT did not run falls back to the vanilla SDR present.
    private boolean hdrWrittenThisFrame;
    // Set true once this frame recorded the world trace that produced the guide buffers. Gates DLSS-FG so an
    // interpolated frame never reprojects against guides left over from a frame that skipped RT.
    private boolean rtRenderedThisFrame;
    // Set true once recordFrame has populated the current rrOutput and exposure image; cleared on resize/destroy.
    private boolean exrSourceReady;
    // Captured before the first UI layer touches HDR, then retained through every generated frame.
    private RtImage fgHdrHudlessImage;
    private boolean fgHdrHudlessCaptured;
    private RtImage fgHdrUiImage;
    private boolean fgHdrUiReady;
    // Composites the combined UI overlay over hdrDisplayImage at paper white, just before present.
    private RtHdrCompositePipeline hdrCompositePipeline;
    private long hdrUiSampler;

    private static final class PushSlot {
        final RtBuffer buffer;
        final RtGpuExecutor.TrackedGraphicsUse graphicsUse = new RtGpuExecutor.TrackedGraphicsUse();

        PushSlot(RtBuffer buffer) {
            this.buffer = buffer;
        }
    }
    // Menu/non-RT present: converts the SDR main target (sRGB) to PQ-encoded at paper white so menus,
    // the title panorama and the loading screen present correctly to the PQ swapchain instead of being
    // raw-copied (misdisplayed). Lazily created; the image is sized to the swapchain.
    private RtSdrPresentPipeline sdrPresentPipeline;
    private RtImage sdrPresentImage;
    // DLSS Frame Generation: per-generated-frame interpolated output images (backbuffer size/format), and
    // the jitter-free reprojection matrices derived from the MV view-projections each frame. In HDR mode
    // these hold DLSSG's raw PQ-encoded output, which is blitted straight to the (PQ) swapchain — no decode
    // needed since the swapchain itself is PQ-native.
    private RtImage[] fgInterp = new RtImage[0];
    private int fgInterpW = -1;
    private int fgInterpH = -1;
    private int fgInterpFormat = Integer.MIN_VALUE;
    private boolean fgReset = true;
    private final Matrix4f fgClipToView = new Matrix4f();
    private final Matrix4f fgClipToPrev = new Matrix4f();
    private final Matrix4f fgPrevToClip = new Matrix4f();
    private final Matrix4f fgMatTmp = new Matrix4f();
    // Guide buffers (first-hit attributes for DLSS-RR): normal+roughness, albedo, depth, motion,
    // specular albedo, and reflection motion.
    private RtImage gNormal;
    private RtImage gAlbedo;
    private RtImage gDepth;
    private RtImage gMotion;
    private RtImage gSpecAlbedo;
    private RtImage gSpecMotion;
    // Display-res RT image the display mapper reads: DLSS-RR writes it (render -> display denoise+upscale), or a
    // linear blit of `output` fills it when RR is off/unavailable (the no-RR reference / fallback).
    private RtImage rrOutput;
    private final RtExposure exposure = new RtExposure();

    // Trace + guide buffers run at render res; composite (display-mapping) runs at display res.
    private int displayW = -1;
    private int displayH = -1;
    private int renderW = -1;
    private int renderH = -1;
    // What ensureOutput last sized the render/guide images for, so a quality change (or RR being
    // toggled) at a fixed window size is noticed even though displayW/displayH didn't change.
    private boolean renderSizeRrEnabled;
    private int renderSizeRrQuality = Integer.MIN_VALUE;

    // Motion-vector reprojection state: the previous frame's camera-relative view-projection and
    // camera position, read into the push constant each frame then advanced at frame end.
    private final Matrix4f mvPrevProjView = new Matrix4f();
    private final Matrix4f mvCurProjView = new Matrix4f();
    private final Matrix4f mvPushMatrix = new Matrix4f();
    private final Matrix4f frameInvViewProj = new Matrix4f();
    private final BlockPos.MutableBlockPos cameraBlockPos = new BlockPos.MutableBlockPos();
    private double mvPrevCamX;
    private double mvPrevCamY;
    private double mvPrevCamZ;
    private float mvCamDeltaX;
    private float mvCamDeltaY;
    private float mvCamDeltaZ;
    private float frameJitterX;
    private float frameJitterY;
    private boolean mvHasPrev;
    private float previousWaterWaveTime;
    private boolean waterWaveTimeValid;
    private long atlasSampler;
    private boolean failed;
    private boolean loggedActive;

    // Camera captured each frame from GameRenderer (unjittered level projection + camera rotation + pos).
    private final Matrix4f frameProjection = new Matrix4f();
    private final Matrix4f frameViewRotation = new Matrix4f();
    private double camX;
    private double camY;
    private double camZ;
    private boolean frameCaptured;
    private long celestialUvAtlasHandle;
    private int celestialUvMoonPhase = -1;
    private float sunU0;
    private float sunV0;
    private float sunU1 = 1f;
    private float sunV1 = 1f;
    private float moonU0;
    private float moonV0;
    private float moonU1 = 1f;
    private float moonV1 = 1f;

    // Per-frame TLAS resources, rebuilt in place from a small ring of persistent slots (see RtAccel.TlasRing).
    private final RtAccel.TlasRing tlasRing = new RtAccel.TlasRing();

    // This frame's TLAS handle, published after prepareTlas so the world-overlay pass (block outline's
    // rayQueryEXT occlusion test) can bind the exact same acceleration structure the primary trace used —
    // same-queue submission order (RtWorldOverlay's transient buffer runs later, same graphics queue)
    // makes the TLAS build's writes visible without an extra semaphore, matching every other overlay
    // feature's reliance on in-order queue execution for this frame's world content.
    private volatile long currentTlasHandle;
    private RtGpuExecutor.GraphicsUse pendingGraphicsUse;

    private RtComposite() {
    }

    /** This frame's TLAS handle (0 if none built yet), for {@code dev.comfyfluffy.caustica.rt.overlay} occlusion queries. */
    public long currentTlasHandle() {
        return currentTlasHandle;
    }

    private static Identifier[] createMoonIds() {
        MoonPhase[] phases = MoonPhase.values();
        Identifier[] ids = new Identifier[phases.length];
        for (int i = 0; i < phases.length; i++) {
            ids[i] = Identifier.withDefaultNamespace("moon/" + phases[i].getSerializedName());
        }
        return ids;
    }

    public boolean hasFailed() {
        return this.failed;
    }

    /** Read-only access to the auto-exposure controller, for diagnostics (F3 entry, frame stats log). */
    public RtExposure exposure() {
        return exposure;
    }

    /** CPU-side snapshot of a residual-exposed fp16 ACEScg frame ready for asynchronous OpenEXR encoding. */
    public record CapturedExr(
            int width,
            int height,
            short[] exposedRgba,
            RtOpenExrWriter.Metadata metadata
    ) {
        public void write(Path outputPath) throws java.io.IOException {
            RtOpenExrWriter.write(outputPath, width, height, exposedRgba, metadata);
        }
    }

    /**
     * Read back the latest RT scene image at the exact input seam of the Look/LMT stage on the render thread.
     *
     * <p>The GPU image stores {@code sceneLinear * preExposure} in fp16. This readback multiplies RGB by
     * the display shader's current 1x1 {@code residualExposure}, in float32, then quantizes the resulting
     * exposure-adjusted scene-linear image to fp16 EXR samples. Metadata keeps both factors so the original
     * scene-linear values can be reconstructed with {@code RGB / (preExposure * residualExposure)}.
     *
     * @return the captured EXR payload, or {@code null} when no active in-world RT frame is available
     */
    public CapturedExr captureLatestResidualExposureExr() {
        RenderSystem.assertOnRenderThread();
        RtContext ctx = RtContext.currentOrNull();
        Minecraft mc = Minecraft.getInstance();
        if (!enabled() || failed || ctx == null || mc == null || mc.level == null
                || !exrSourceReady || rrOutput == null || exposure.image() == null
                || displayW <= 0 || displayH <= 0 || pendingGraphicsUse != null) {
            return null;
        }

        long pixelCount = Math.multiplyExact((long) displayW, (long) displayH);
        long rgbaBytes = Math.multiplyExact(pixelCount, 4L * Short.BYTES);
        long totalBytes = Math.addExact(rgbaBytes, Float.BYTES);
        if (pixelCount > Integer.MAX_VALUE / 4L) {
            throw new IllegalArgumentException("EXR capture is too large for a Java array: "
                    + displayW + "x" + displayH);
        }

        // All ordinary frame commands have been submitted before the F2 key is handled. Drain them before
        // a private one-shot copy so rrOutput and the exposure image describe the same completed frame.
        ctx.waitIdle();
        RtBuffer readback = ctx.createReadbackBuffer(totalBytes, "residual-exposure EXR readback");
        try {
            ctx.submitSync(cmd -> recordExrReadback(ctx, cmd, readback, rgbaBytes));
            readback.invalidate();

            float residualExposure = MemoryUtil.memGetFloat(readback.mapped + rgbaBytes);
            RtExposure.CaptureMetadata exposureMetadata = exposure.captureMetadata(residualExposure);
            short[] exposedRgba = new short[Math.toIntExact(pixelCount * 4L)];
            for (int sample = 0; sample < exposedRgba.length; sample++) {
                short storedHalf = MemoryUtil.memGetShort(readback.mapped + (long) sample * Short.BYTES);
                float value = Float.float16ToFloat(storedHalf);
                if ((sample & 3) != 3) {
                    value *= residualExposure;
                }
                // Residual exposure is expected to keep this seam comfortably centred in fp16. Clamp only
                // true outliers/infinities and scrub NaN so a pathological sample cannot poison grading tools.
                value = Float.isFinite(value) ? Math.clamp(value, -65504.0f, 65504.0f) : 0.0f;
                exposedRgba[sample] = Float.floatToFloat16(value);
            }

            return new CapturedExr(
                    displayW,
                    displayH,
                    exposedRgba,
                    new RtOpenExrWriter.Metadata(
                            exposureMetadata.preExposure(),
                            exposureMetadata.residualExposure(),
                            exposureMetadata.absoluteExposure(),
                            exposureMetadata.mode(),
                            exposureMetadata.evScene(),
                            exposureMetadata.evTarget(),
                            exposureMetadata.evApplied(),
                            LOOK.id() + "@" + LOOK.packageVersion(),
                            frameCounter));
        } finally {
            readback.destroy();
        }
    }

    /**
     * Export the latest RT scene image at the exact input seam of the Look/LMT stage.
     *
     * @return {@code true} when a current RT frame was available and written
     */
    public boolean exportLatestResidualExposureExr(Path outputPath) throws java.io.IOException {
        CapturedExr captured = captureLatestResidualExposureExr();
        if (captured == null) {
            return false;
        }
        captured.write(outputPath);
        return true;
    }

    private void recordExrReadback(RtContext ctx, VkCommandBuffer cmd, RtBuffer readback, long exposureOffset) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd,
                     "residual-exposure EXR readback")) {
            VkImageMemoryBarrier.Buffer imageBarriers = VkImageMemoryBarrier.calloc(2, stack);
            imageBarriers.get(0).sType$Default()
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(rrOutput.image);
            imageBarriers.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .levelCount(1).layerCount(1);
            imageBarriers.get(1).sType$Default()
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(exposure.image().image);
            imageBarriers.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .levelCount(1).layerCount(1);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, imageBarriers);

            VkBufferImageCopy.Buffer sceneCopy = VkBufferImageCopy.calloc(1, stack);
            sceneCopy.get(0).bufferOffset(0L);
            sceneCopy.get(0).imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            sceneCopy.get(0).imageExtent().set(displayW, displayH, 1);
            VK10.vkCmdCopyImageToBuffer(cmd, rrOutput.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    readback.handle, sceneCopy);

            VkBufferImageCopy.Buffer exposureCopy = VkBufferImageCopy.calloc(1, stack);
            exposureCopy.get(0).bufferOffset(exposureOffset);
            exposureCopy.get(0).imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            exposureCopy.get(0).imageExtent().set(1, 1, 1);
            VK10.vkCmdCopyImageToBuffer(cmd, exposure.image().image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    readback.handle, exposureCopy);

            VkMemoryBarrier.Buffer hostBarrier = VkMemoryBarrier.calloc(1, stack);
            hostBarrier.get(0).sType$Default().srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_HOST_BIT, 0, hostBarrier, null, null);
        }
    }

    /**
     * Whether the current frame must retain vanilla world rendering while RT resource state converges.
     *
     * <p>The composite still runs at the normal seam so it can consume the one-frame epoch gate or observe
     * the newly uploaded atlas. This method only prevents {@code LevelRenderer} from being cancelled before
     * a deliberately transient {@link #composite} return. Such a return is not a renderer failure and must
     * not trip {@code VanillaRenderController}'s permanent safety latch.</p>
     */
    public boolean requiresVanillaWorldFallback() {
        // Pipeline creation publishes a new material epoch and deliberately makes composite() return
        // false once so RtTerrain can apply the matching full clear. Keep vanilla alive for that bring-up
        // frame; otherwise LevelRenderer is cancelled before composite() discovers it must fall back and
        // VanillaRenderController permanently latches the resulting missing replacement frame.
        if (reloadInProgress) {
            return true;
        }
        if (worldPipeline == null || !materialBindingsReady) {
            return true;
        }
        if (materialEpochTraceGate) {
            return true;
        }
        if (RtEntityTextures.maxTextures() > bindlessTextureCapacity) {
            return true;
        }
        return false;
    }

    /**
     * Clear failure latches across RT subsystems on an explicit render-state invalidation (F3+A, dimension
     * change) so RT re-arms after a transient error instead of staying on vanilla until restart. A
     * deterministic failure latches again on the next frame (bounded log spam: one error line per invalidation).
     */
    public void resetFailureLatch() {
        if (failed) {
            failed = false;
            CausticaMod.LOGGER.info("RT failure latch cleared by render-state invalidation; retrying RT");
        }
        dev.comfyfluffy.caustica.client.VanillaRenderController.INSTANCE.resetFailureLatch();
        RtWorldOverlay.INSTANCE.resetFailureLatch();
        RtUiOverlay.resetFailureLatch();
        RtDlssRr.INSTANCE.resetFailureLatch();
        RtDlssFg.INSTANCE.resetFailureLatch();
        RtFramePresenter.INSTANCE.resetFailureLatch();
    }

    /**
     * Reset temporal history, world-scoped entity caches, and failure latches on a full render-state
     * invalidation ({@code LevelExtractor.allChanged()}: dimension switch, render-distance change, F3+A).
     */
    public void onRenderStateInvalidated() {
        mvHasPrev = false;
        waterWaveTimeValid = false;
        fgReset = true;
        resetExposureHistory();
        RtDlssRr.INSTANCE.requestHistoryReset();
        RtDlssFg.INSTANCE.requestHistoryReset();
        RtEntities.INSTANCE.clearWorldCaches();
        RtDynamicLights.INSTANCE.reset();
        resetFailureLatch();
    }

    /** Capture the frame's camera for the next composite. Called from GameRendererMixin. */
    public void captureFrame(Matrix4f projection, Matrix4fc viewRotation, double cameraX, double cameraY, double cameraZ) {
        frameProjection.set(projection);
        frameViewRotation.set(viewRotation);
        camX = cameraX;
        camY = cameraY;
        camZ = cameraZ;
        frameCaptured = true;
    }

    /** Reset exposure filtering after an explicit render-state invalidation such as F3+A. */
    public void resetExposureHistory() {
        exposure.requestReset();
    }

    /**
     * The frame's forward camera-relative view-projection (jitter-free), matching what the raygen stages
     * traced with — overlay raster passes ({@code dev.comfyfluffy.caustica.rt.overlay}) reuse it so their content lands
     * pixel-exact on the RT image. Valid after {@code updateMotion} ran this frame; do not mutate.
     */
    public Matrix4fc currentViewProjection() {
        return mvCurProjView;
    }

    /**
     * Reset per-frame present state at the very start of {@link net.minecraft.client.renderer.GameRenderer}
     * render (before any RT work). Critical for menu/no-world frames: {@link #composite()} is only called
     * while a level is rendering ({@code WorldRenderScaler} opens its window in {@code renderLevel}), so on
     * menu frames {@code composite} never runs and {@code hdrWrittenThisFrame} would otherwise keep its stale
     * {@code true} from the last world frame — presenting a black/stale HDR image behind the menu. Clearing it
     * here every frame makes {@link #isHdrPresentActive()} false on menu frames so the SDR convert-present path
     * runs instead.
     */
    public void beginFrame() {
        if (pendingGraphicsUse != null) {
            throw new IllegalStateException("Previous RT graphics use was never completed");
        }
        RtFrameStats.FRAME.beginIfInactive();
        frameCaptured = false;
        rtRenderedThisFrame = false;
        hdrWrittenThisFrame = false;
        fgHdrHudlessCaptured = false;
        fgHdrUiReady = false;
        currentTlasHandle = 0L;
    }

    /** This frame's completion token, valid until {@link #finishGraphicsUse()} signals it. */
    public RtGpuExecutor.GraphicsUse currentGraphicsUse() {
        RenderSystem.assertOnRenderThread();
        return pendingGraphicsUse;
    }

    /** Signal this RT frame's shared completion token after its final TLAS consumer (world overlay). */
    public void finishGraphicsUse() {
        RtGpuExecutor.GraphicsUse graphicsUse = pendingGraphicsUse;
        if (graphicsUse == null) {
            return;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            throw new IllegalStateException("RT context disappeared before graphics use completed");
        }
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice()
                .createCommandEncoder()).caustica$getBackend();
        ctx.gpuExecutor().endGraphicsUse(encoder, graphicsUse);
        pendingGraphicsUse = null;
    }

    public void endFrame() {
        RtFrameStats.FRAME.end();
    }

    public boolean composite(GpuTexture nativeColor, int width, int height) {
        frameCounter++; // global frame serial used by remaining per-frame/entity rings and diagnostics
        VulkanDiagnostics.setInFlight("graphics-latest", "frame=" + frameCounter + " size=" + width + "x" + height);
        hdrWrittenThisFrame = false; // set true again below once this frame's HDR display image is written
        rtRenderedThisFrame = false;
        if (failed) {
            return false;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null) {
            return false;
        }
        ctx.gpuExecutor().throwIfFailed();
        // Count-bounded terrain streaming (dispatch/drain/build kick) runs here once per render frame — before
        // the ready gate below, because it is what MAKES terrain ready during the initial fill.
        try {
            RtTerrain.frame(ctx);
        } catch (Throwable t) {
            ctx.gpuExecutor().throwIfFailed();
            failed = true;
            CausticaMod.LOGGER.error("RT terrain streaming failed; reverting to vanilla path", t);
            return false;
        }
        if (RtTerrain.currentOrNull() == null || !frameCaptured || Minecraft.getInstance().level == null) {
            // No world this frame (incl. after quitting to the title — terrain residency + frameCaptured can
            // linger until an explicit invalidate, which would otherwise present a stale/empty HDR image as a
            // black menu background). Skip RT so the present path falls back to vanilla SDR / the PQ SDR
            // convert path, which shows the menu + panorama correctly.
            return false;
        }
        try {
            if (displayPipeline == null) {
                displayPipeline = RtDisplayPipeline.create(ctx);
            }
            if (bloomPipeline == null) {
                bloomPipeline = RtBloomPipeline.create(ctx);
            }
            if (skyLut == null) {
                // Normally already created by ensureWorld before the pipeline exists at all; this only
                // fires if render() somehow runs before the tick-driven ensureResourcesReady has, which
                // ensureWorld's own binding order otherwise guarantees never happens.
                skyLut = RtSkyLut.create(ctx);
            }
            if (debugPresentPipeline == null) {
                debugPresentPipeline = RtDebugPresentPipeline.create(ctx);
            }
            if (sdrToneLut == null) {
                sdrToneLut = RtToneLut.load(ctx, "sdr_aces2_rec709.bin");
            }
            // The mastering target is live, so track it each frame.
            int wantedHdrNits = CausticaConfig.Rt.Hdr.PEAK_NITS.value();
            if (hdrToneLut == null || loadedHdrLutNits != wantedHdrNits) {
                RtToneLut newHdrLut = RtToneLut.load(ctx, "hdr_aces2_rec2020_" + wantedHdrNits + "nit.bin");
                if (newHdrLut.size != sdrToneLut.size) {
                    // display.comp's lutSize push constant is shared by both LUT samples (see
                    // lutTexCoord()); bake_display_lut.py currently always sizes both the same, but
                    // this would silently misalign one LUT's edge texels if that ever changed.
                    newHdrLut.destroy();
                    throw new IllegalStateException("SDR/HDR tone LUT size mismatch: "
                            + sdrToneLut.size + " vs " + newHdrLut.size);
                }
                if (hdrToneLut != null) {
                    ctx.waitIdle(); // nits-step change is rare; no in-flight frame may sample the old LUT
                    hdrToneLut.destroy();
                }
                hdrToneLut = newHdrLut;
                loadedHdrLutNits = wantedHdrNits;
            }
            // The scene-referred LMT is part of the immutable versioned look package and shared by
            // both SDR and HDR output transforms. It cannot be switched independently from the
            // package's exposure and photometric anchors.
            if (lookLut == null) {
                lookLut = RtToneLut.loadResource(ctx, LOOK.lmtResource());
            }
            // During a resource reload the world pipeline is torn down so descriptors do not retain old
            // atlas/entity textures; skip RT until the reload finishes and the new block atlas view is valid.
            if (reloadInProgress || blockAlbedoAtlasView() == 0L) {
                return false;
            }
            ensureOutput(ctx, width, height);
            // ensureOutput's rebuild path (only taken on resize/RR-setting change) already rebinds
            // displayPipeline's descriptor set; this covers the case ensureOutput early-returned but
            // hdrToneLut/lookLut may have been hot-swapped just above; setImages is a no-op if the bound
            // views already match, so this is cheap on every other frame.
            RtToneLut boundLookLut = lookLut;
            displayPipeline.setImages(displayImage.view, rrOutput.view, exposure.image().view, hdrDisplayImage.view,
                    sdrToneLut.view(), sdrToneLut.sampler(), hdrToneLut.view(), hdrToneLut.sampler(),
                    boundLookLut.view(), boundLookLut.sampler(), bloomLevels[0].view, bloomPipeline.sampler());
            bloomPipeline.setImages(rrOutput.view, exposure.image().view, bloomLevels);
            debugPresentPipeline.setImages(displayImage.view, gNormal.view, gAlbedo.view, gDepth.view,
                    gMotion.view, gSpecAlbedo.view, gSpecMotion.view, rrOutput.view, exposure.image().view,
                    exposure.stateBuffer());
            // Cheap idempotent check every frame (not just on resize): if the exposure mode is switched
            // manual -> auto at runtime (video settings), the auto-mode histogram/state/pipeline must be
            // allocated before recordFrame's exposure.record() below needs them, or it throws.
            exposure.ensureResources(ctx);
            refreshPipelineShapeIfNeeded(ctx);
            RtPipeline active = ensureWorld(ctx);
            refreshMaterialBindingsIfNeeded(ctx);
            if (materialEpochTraceGate) {
                materialEpochTraceGate = false;
                return false;
            }
            updateMotion();
            recordFrame(ctx, active, nativeColor);
            if (!loggedActive) {
                loggedActive = true;
                CausticaMod.LOGGER.info("RT composite active (terrain): {}x{}, RT output replaces the world target", width, height);
            }
            return true;
        } catch (Throwable t) {
            ctx.gpuExecutor().throwIfFailed();
            failed = true;
            CausticaMod.LOGGER.error("RT composite failed; reverting to vanilla path", t);
            return false;
        }
    }

    /**
     * Bring the world pipeline + LabPBR atlases up as soon as we're in a world and the block atlas is
     * loaded — <em>before</em> terrain tessellates — so the immutable material snapshot is available to
     * the first worker section. Driven from the client tick ahead of {@link RtTerrain#update}. No-op once
     * the pipeline exists, while a reload rebuild is pending (the reload path rebuilds against the new
     * atlas), or until we're in a world with the atlas ready. The heavy {@code _s}/{@code _n} atlases are
     * deliberately not built at the menu — only once a world is entered.
     */
    public void ensureResourcesReady(RtContext ctx) {
        if (failed || worldPipeline != null || reloadInProgress) {
            return;
        }
        if (Minecraft.getInstance().level == null || blockAlbedoAtlasView() == 0L) {
            return;
        }
        try {
            ensureWorld(ctx);
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("RT resource bring-up failed; reverting to vanilla path", t);
        }
    }

    private RtPipeline ensureWorld(RtContext ctx) {
        if (worldPipeline == null) {
            // Must exist before bindWorldTextures below writes the sky-LUT descriptors. This is the
            // earliest possible bind: ensureResourcesReady drives this from the client tick, ahead of the
            // render()/composite path. bindWorldTextures only ever runs again on a
            // resource reload, so a skyLut that is still null on this first call stays permanently unbound
            // and every miss/raygen sky sample reads the pre-vkUpdateDescriptorSets undefined descriptor
            // (VUID-vkCmdTraceRaysKHR-None-08114).
            if (skyLut == null) {
                skyLut = RtSkyLut.create(ctx);
            }
            bindlessTextureCapacity = RtEntityTextures.maxTextures();
            worldPipeline = RtPipeline.create(ctx, new String[]{
                            RtDeviceBringup.worldPrimaryRaygenShader(),
                            RtDeviceBringup.worldRaygenShader()},
                    new String[]{"sky.rmiss.spv", "guide.rmiss.spv"},
                    "closest_hit.rchit.spv", "any_hit.rahit.spv",
                    WorldPushConstantsData.BYTE_SIZE, bindlessTextureCapacity);
            // Per-frame world data lives in this BDA ring; the pipeline pushes its address and hot fields.
            if (pushRing == null) {
                pushRing = new PushSlot[PUSH_RING];
                for (int i = 0; i < PUSH_RING; i++) {
                    pushRing[i] = new PushSlot(ctx.createSequentialBuffer(WORLD_PUSH_SIZE,
                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, "rt world push " + i));
                }
            }
            if (output != null) {
                worldPipeline.setStorageImage(output.view);
                bindGuideImages();
            }
            bindWorldTextures(ctx);
        }
        // The TLAS is rebuilt and bound per frame in recordFrame since dynamic entity content animates
        // the instance set every frame.
        return worldPipeline;
    }

    private void refreshPipelineShapeIfNeeded(RtContext ctx) {
        if (worldPipeline == null || reloadInProgress) {
            return;
        }
        int desiredBindlessCapacity = RtEntityTextures.maxTextures();
        if (desiredBindlessCapacity <= bindlessTextureCapacity) {
            return;
        }
        ctx.waitIdle();
        worldPipeline.destroy();
        worldPipeline = null;
        bindlessTextureCapacity = 0;
        materialBindingsReady = false;
    }

    /**
     * Resolve + bind every world-pipeline texture: the block atlas (binding 2 + bindless fallback slot 0)
     * and the canonical material page bundles in reserved bindless slots. Shared by first creation and
     * the post-reload rebind. Resets the entity bindless registry, recreates material pages, builds
     * the shared material registry, and invalidates old-epoch geometry before tracing resumes.
     */
    private void bindWorldTextures(RtContext ctx) {
        long sampler = atlasSampler(ctx);
        long atlasView = blockAlbedoAtlasView();
        worldPipeline.setBlockAlbedoAtlas(atlasView, sampler);
        // Bindless slot 0 = fallback texture (the block atlas) so an entity whose texture can't be
        // resolved samples something defined rather than an unbound (partially-bound) descriptor.
        RtBlockMaterials.INSTANCE.reset();
        RtMaterialOverrides materialOverrides = RtMaterialOverrides.load();
        RtEmissionSemantics emissionSemantics = RtEmissionSemantics.analyze();
        RtBlockMaterials.INSTANCE.prepareAll(ctx, bindlessTextureCapacity, emissionSemantics, materialOverrides);
        RtEntityTextures.INSTANCE.reset(bindlessTextureCapacity);
        RtEntities.INSTANCE.clearWorldCaches();
        worldPipeline.setEntityAlbedoTexture(0, atlasView, sampler);
        RtBlockMaterials.INSTANCE.bindPages(worldPipeline, sampler);
        RtMaterialRegistry.INSTANCE.rebuild(ctx, RtBlockMaterials.INSTANCE, materialOverrides);
        materialBindingsReady = true;
        // Bind the vanilla celestials atlas (sun + moon phases) for sky.rmiss. The shader only samples it
        // inside the sun/moon discs, so the block-atlas fallback is never read if the celestials atlas isn't ready.
        long celView = celestialsAtlasView();
        if (worldPipeline.hasSkyAtlas()) {
            worldPipeline.setSkyAtlas(celView != 0L ? celView : atlasView, sampler);
            // Atmosphere LUTs live for the device's lifetime, but the world pipeline's descriptor sets do
            // not (a resource reload rebuilds it), so rebind them alongside the atlas.
            if (skyLut != null) {
                worldPipeline.setSkyLuts(skyLut.skyViewView(), skyLut.transmittanceView(),
                        skyLut.sampler());
            }
        }
        setCelestialUvAtlas(celView);
        // Atlas UVs and material IDs are one resource epoch. Drop old terrain as a unit rather than
        // incrementally displaying old UVs/IDs against the new atlas/table.
        RtTerrain.requestFullClear();
        materialEpochTraceGate = true;
    }

    private void refreshMaterialBindingsIfNeeded(RtContext ctx) {
        if (worldPipeline == null || reloadInProgress) {
            return;
        }
        if (!materialBindingsReady) {
            bindWorldTextures(ctx);
        }
    }

    /** Vulkan image-view of the vanilla celestials atlas (sun + moon-phase sprites), or 0 if unavailable. */
    private static long celestialsAtlasView() {
        try {
            GpuTextureView view = Minecraft.getInstance().getAtlasManager()
                    .getAtlasOrThrow(AtlasIds.CELESTIALS).getTextureView();
            return vkImageView(view);
        } catch (Exception e) {
            return 0L;
        }
    }

    /**
     * Drains in-flight RT work and destroys the world pipeline at the start of a resource reload so no
     * descriptor set retains old block/entity/font atlas textures while Minecraft frees them. Re-enablement
     * occurs once {@link #onResourceReloadFinished()} fires after the new pack completes loading.
     */
    public void onResourceReloadStart() {
        reloadInProgress = true;
        materialBindingsReady = false;
        setCelestialUvAtlas(0L);
        RtEntities.INSTANCE.onResourceReload();
        RtWorldOverlay.INSTANCE.onResourceReload();
        if (skyLut != null) {
            skyLut.invalidateStaticLuts();
        }
        RtContext ctx = RtContext.currentOrNull();
        // Invalidate and join terrain worker tasks before the pipeline/material teardown below, so no worker
        // can still reference the textures the reload is about to replace.
        RtTerrain.onResourceReloadStart(ctx);
        if (ctx != null) {
            ctx.waitIdle();
            if (worldPipeline != null) {
                worldPipeline.destroy();
                worldPipeline = null;
                bindlessTextureCapacity = 0;
            }
            RtMaterialRegistry.INSTANCE.destroy();
        }
    }

    /** Clears the reload gate once Minecraft finishes reloading resource packs (or aborts recovery). */
    public void onResourceReloadFinished() {
        reloadInProgress = false;
    }

    /** Bind the guide buffers into the world pipeline's extra storage-image slots. */
    private void bindGuideImages() {
        if (worldPipeline == null || gNormal == null) {
            return;
        }
        worldPipeline.setExtraStorageImage(0, gNormal.view);
        worldPipeline.setExtraStorageImage(1, gAlbedo.view);
        worldPipeline.setExtraStorageImage(2, gDepth.view);
        worldPipeline.setExtraStorageImage(3, gMotion.view);
        worldPipeline.setExtraStorageImage(4, gSpecAlbedo.view);
        worldPipeline.setExtraStorageImage(5, gSpecMotion.view);
    }

    private void destroyGuideImages() {
        if (gNormal != null) {
            gNormal.destroy();
            gNormal = null;
        }
        if (gAlbedo != null) {
            gAlbedo.destroy();
            gAlbedo = null;
        }
        if (gDepth != null) {
            gDepth.destroy();
            gDepth = null;
        }
        if (gMotion != null) {
            gMotion.destroy();
            gMotion = null;
        }
        if (gSpecAlbedo != null) {
            gSpecAlbedo.destroy();
            gSpecAlbedo = null;
        }
        if (gSpecMotion != null) {
            gSpecMotion.destroy();
            gSpecMotion = null;
        }
        if (rrOutput != null) {
            rrOutput.destroy();
            rrOutput = null;
        }
    }

    private void ensureOutput(RtContext ctx, int width, int height) {
        // Debug presentation is downstream of the ordinary frame graph and must not change the image
        // being inspected. In particular, toggling it must not rebuild at native resolution or disable
        // the RR path whose render-resolution guide inputs the debug pass visualizes.
        boolean rrEnabled = RtDlssRr.enabled();
        int rrQuality = rrEnabled ? RtDlssRr.quality() : Integer.MIN_VALUE;
        if (output != null && continuationQueue != null
                && displayImage != null && hdrDisplayImage != null && rrOutput != null
                && bloomLevels.length > 0 && exposure.ready()
                && displayW == width && displayH == height
                && renderSizeRrEnabled == rrEnabled && renderSizeRrQuality == rrQuality) {
            return;
        }
        ctx.waitIdle(); // resize is rare; no in-flight frame may use the old image/descriptor
        exrSourceReady = false;
        if (displayImage != null) {
            displayImage.destroy();
            displayImage = null;
        }
        if (hdrDisplayImage != null) {
            hdrDisplayImage.destroy();
            hdrDisplayImage = null;
        }
        destroyBloomLevels();
        if (output != null) {
            output.destroy();
            output = null;
        }
        if (continuationQueue != null) {
            continuationQueue.destroy();
            continuationQueue = null;
        }
        destroyGuideImages();

        displayW = width;
        displayH = height;
        // The path tracer + its guide buffers run at render res; DLSS-RR (or a fallback blit) upscales
        // to display res. With RR off there is no reconstruction pass, so trace at 1:1 for a faithful reference.
        // With RR on, ask NGX what render resolution its chosen quality mode actually expects rather
        // than assuming a fixed ratio: different quality modes (and driver versions) use different
        // ratios, and DLSSD's own optimal-settings query is the source of truth for what it will accept.
        int[] optimal = rrEnabled ? RtDlssRr.INSTANCE.queryOptimalRenderSize(width, height) : null;
        boolean effectiveRr = optimal != null && RtDlssRr.enabled();
        renderW = optimal != null ? optimal[0] : width;
        renderH = optimal != null ? optimal[1] : height;
        renderSizeRrEnabled = effectiveRr;
        renderSizeRrQuality = effectiveRr ? rrQuality : Integer.MIN_VALUE;

        // RT traces and DLSS-RR reconstruct scene-linear ACEScg in an HDR R16G16B16A16_SFLOAT target,
        // so radiance > 1 and wide-gamut colour survive to the display seam. displayImage stays
        // R8G8B8A8 to match the main target it is copied into
        // (vkCmdCopyImage requires texel-size-compatible formats).
        output = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "trace color " + renderW + "x" + renderH);
        long pixelRecords = Math.multiplyExact((long) renderW, (long) renderH);
        long continuationBytes = Math.multiplyExact(
                Math.multiplyExact(pixelRecords, 2L), PATH_RECORD_BYTES);
        continuationQueue = ctx.createBuffer(continuationBytes,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
                "path continuation queue " + renderW + "x" + renderH + "x2");
        displayImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM, "RT display image " + width + "x" + height);
        // PQ-encoded ([0,1], ST.2084) HDR display image, written in parallel by display.comp when HDR mode is active.
        hdrDisplayImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "RT HDR display image " + width + "x" + height);
        // Bloom pyramid. Level 0 is half display resolution (the prefilter's 13-tap already covers a 5x5
        // display-pixel footprint, so nothing is lost by starting there); each further level halves again
        // until the look package's level count or the smallest useful size is reached.
        int bloomWidth = Math.max(1, (width + 1) / 2);
        int bloomHeight = Math.max(1, (height + 1) / 2);
        int bloomLevelCount = RtBloomPipeline.levelsFor(bloomWidth, bloomHeight, LOOK.bloom().levels());
        bloomLevels = new RtImage[bloomLevelCount];
        for (int level = 0; level < bloomLevelCount; level++) {
            bloomLevels[level] = ctx.createStorageImage(bloomWidth, bloomHeight,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT bloom level " + level + " " + bloomWidth + "x" + bloomHeight);
            bloomWidth = Math.max(1, bloomWidth / 2);
            bloomHeight = Math.max(1, bloomHeight / 2);
        }
        // Guide buffers match the trace (render) resolution; DLSS-RR consumes them at render res.
        gNormal = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide normal roughness " + renderW + "x" + renderH);
        gAlbedo = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide diffuse albedo " + renderW + "x" + renderH);
        gDepth = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32_SFLOAT, "guide linear depth " + renderW + "x" + renderH);
        gMotion = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT, "guide motion " + renderW + "x" + renderH);
        gSpecAlbedo = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide specular albedo " + renderW + "x" + renderH);
        gSpecMotion = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT, "guide specular motion " + renderW + "x" + renderH);
        // Display-res RT image the display mapper reads. Always present (DLSS-RR target, or blit-upscale fallback).
        rrOutput = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "DLSS-RR output " + width + "x" + height);
        exposure.ensureResources(ctx);

        mvHasPrev = false; // recreated images -> first MV frame is zero
        waterWaveTimeValid = false;
        if (worldPipeline != null) {
            worldPipeline.setStorageImage(output.view);
            bindGuideImages();
        }
        RtToneLut boundLookLut = lookLut;
        displayPipeline.setImages(displayImage.view, rrOutput.view, exposure.image().view, hdrDisplayImage.view,
                sdrToneLut.view(), sdrToneLut.sampler(), hdrToneLut.view(), hdrToneLut.sampler(),
                boundLookLut.view(), boundLookLut.sampler(), bloomLevels[0].view, bloomPipeline.sampler());
        bloomPipeline.setImages(rrOutput.view, exposure.image().view, bloomLevels);
        debugPresentPipeline.setImages(displayImage.view, gNormal.view, gAlbedo.view, gDepth.view,
                gMotion.view, gSpecAlbedo.view, gSpecMotion.view, rrOutput.view, exposure.image().view,
                exposure.stateBuffer());
    }

    private void destroyBloomLevels() {
        for (RtImage level : bloomLevels) {
            if (level != null) {
                level.destroy();
            }
        }
        bloomLevels = new RtImage[0];
    }

    /**
     * Compute this frame's motion-vector push data: the matrix that projects a current world point
     * into the previous frame's clip space, plus the per-frame camera translation. On the first frame
     * (or after a reset) push the current view-projection with zero delta so MVs come out zero.
     */
    private void updateMotion() {
        mvCurProjView.set(frameProjection).mul(frameViewRotation);
        if (mvHasPrev) {
            mvPushMatrix.set(mvPrevProjView);
            mvCamDeltaX = (float) (camX - mvPrevCamX);
            mvCamDeltaY = (float) (camY - mvPrevCamY);
            mvCamDeltaZ = (float) (camZ - mvPrevCamZ);
        } else {
            mvPushMatrix.set(mvCurProjView);
            mvCamDeltaX = 0f;
            mvCamDeltaY = 0f;
            mvCamDeltaZ = 0f;
        }
        mvPrevProjView.set(mvCurProjView);
        mvPrevCamX = camX;
        mvPrevCamY = camY;
        mvPrevCamZ = camZ;
        mvHasPrev = true;
    }

    private void recordFrame(RtContext ctx, RtPipeline active, GpuTexture nativeColor) {
        long dstImage = vkImage(nativeColor);
        boolean rrPath = RtDlssRr.enabled();
        if (rrPath && !RtDlssRr.INSTANCE.featureReadyFor(renderW, renderH, displayW, displayH)) {
            // Create the RR feature in its own synchronous submit so an aborted frame command buffer
            // never leaves an unsubmitted native feature handle cached as ready.
            ctx.submitSync(c -> RtDlssRr.INSTANCE.ensureFeature(c.address(), renderW, renderH, displayW, displayH));
        }
        boolean rrReady = rrPath && RtDlssRr.INSTANCE.featureReadyFor(renderW, renderH, displayW, displayH);
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice().createCommandEncoder()).caustica$getBackend();
        RtGpuExecutor gpuExecutor = ctx.gpuExecutor();
        // Reserve the graphics-use value that guards this frame's reusable TLAS and entity resources.
        RtGpuExecutor.GraphicsUse graphicsUse = gpuExecutor.beginGraphicsUse(encoder);
        RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter = gpuExecutor.graphicsUseWaiter();
        // Reuse a completed readback slot, then latch one pre-exposure value for both raygen and resolve.
        // This belongs after the timeline snapshot and before any world push data is written.
        exposure.beginFrame(graphicsUseWaiter);
        pendingGraphicsUse = graphicsUse;
        boolean executed = false;
        boolean skyStaticBaked = false;
        RtEntities.FrameEntities frameEntities = null;
        RtAccel.PreparedTlas frameTlas;
        try {
            VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
            RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_COMMAND_BUFFER, cmd.address(), "composite command buffer");
            int debugView = debugView();
            RtTerrain terrain = RtTerrain.currentOrNull();
            try (MemoryStack stack = MemoryStack.stackPush(); RtDebugLabels.Scope frameLabel = RtDebugLabels.scope(ctx, cmd, "composite frame")) {
                // RR drives the upscale: trace + jitter at render res, DLSS-RR denoises+upscales to display.
                // A debug view observes this ordinary path; it never changes jitter or disables RR.
                float jitterX = 0f;
                float jitterY = 0f;
                if (rrReady) {
                    CausticaJitter.INSTANCE.prepare(renderW, renderH, displayW);
                    jitterX = CausticaJitter.INSTANCE.jitterPixelsX() * jitterSignX();
                    jitterY = CausticaJitter.INSTANCE.jitterPixelsY() * jitterSignY();
                }
                frameJitterX = jitterX;
                frameJitterY = jitterY;

                boolean rrDone = false;
                // Select the next BDA ring slot; the generated WorldPushData serializer fills it once all
                // frame-derived values (including entity addresses and block-breaking entries) are known.
                pushSlot = (pushSlot + 1) % PUSH_RING;
                PushSlot selectedPushSlot = pushRing[pushSlot];
                graphicsUseWaiter.await(selectedPushSlot.graphicsUse);
                selectedPushSlot.graphicsUse.mark(graphicsUse);
                RtBuffer pushBuf = selectedPushSlot.buffer;
                ByteBuffer push = MemoryUtil.memByteBuffer(pushBuf.mapped, WORLD_PUSH_SIZE);
                frameInvViewProj.set(frameProjection).mul(frameViewRotation).invert();
                // flags: camera-in-water (so the path tracer starts in the water medium when the eye is
                // submerged, fixing the air→water first-segment orientation) and animated water normals.
                // Bit 1 remains unused to avoid conflicting with stale external readers.
                int flags = 0;
                var level = Minecraft.getInstance().level;
                if (level != null) {
                    cameraBlockPos.set(Mth.floor(camX), Mth.floor(camY), Mth.floor(camZ));
                    // Height-aware, mirroring vanilla's own Camera.getFluidInCamera(): a plain block-granular
                    // test wrongly flags the eye submerged anywhere in a water column's top block, even well
                    // above its actual surface (shallow/flowing water, or standing with your head just over a
                    // source block).
                    FluidState fs = level.getFluidState(cameraBlockPos);
                    if (fs.is(FluidTags.WATER) && camY < cameraBlockPos.getY() + fs.getHeight(level, cameraBlockPos)) {
                        flags |= 0b01;
                    }
                }
                if (waterWaves()) {
                    flags |= 0b10000; // animated water wave normals
                }
                boolean specGuidesNeeded = rrPath || debugView != 0;
                boolean transmissionGuidesNeeded = specGuidesNeeded
                        || CausticaConfig.Rt.Fg.ENABLED.value()
                        || exposure.isAutoMode();
                if (specGuidesNeeded) {
                    flags |= 0b100000; // WORLD_FLAG_SPEC_GUIDES
                }
                if (transmissionGuidesNeeded) {
                    flags |= 0b1000000; // WORLD_FLAG_TRANSMISSION_GUIDES
                }

                // Water parameters: camera-biome tint plus wrapped animation time. Per-water-body tint
                // comes from the primitive; this is the fallback for a camera already inside the medium.
                float wtr = 0.25f, wtg = 0.46f, wtb = 0.9f; // neutral ocean-ish default if no level/biome
                if (level != null) {
                    int wc = BiomeColors.getAverageWaterColor(level, cameraBlockPos);
                    wtr = ((wc >> 16) & 0xFF) / 255f;
                    wtg = ((wc >> 8) & 0xFF) / 255f;
                    wtb = (wc & 0xFF) / 255f;
                }
                float waterWaveTime = (float) (System.nanoTime() / 1.0e9 % 3600.0);
                float waterWaveDelta = waterWaveTime - previousWaterWaveTime;
                // A first frame, long pause, or one-hour phase wrap has no adjacent wave frame to reproject.
                // Use the current phase so the reflection MV is neutral instead of manufacturing a huge jump.
                float priorWaterWaveTime = waterWaveTimeValid
                        && waterWaveDelta >= 0f && waterWaveDelta <= 0.25f
                        ? previousWaterWaveTime : waterWaveTime;
                previousWaterWaveTime = waterWaveTime;
                waterWaveTimeValid = true;
                Float4 waterParams = linearAcesCgFromSrgb(wtr, wtg, wtb, waterWaveTime);
                // Wave-domain anchor: the terrain rebase origin reduced mod 4096 (kept small for shader
                // float precision). hitPos.xz (rebased) + anchor reconstructs a world-pinned coordinate, so the
                // ripple pattern stays fixed in the world as the player moves and the rebase origin shifts.
                Float4 waterAnchor = new Float4(terrain.blockX & WATER_ANCHOR_MASK,
                        terrain.blockZ & WATER_ANCHOR_MASK, priorWaterWaveTime, 0f);

                // Terrain publications carry a revision; the TLAS ring caches that static range. Dynamic
                // instances and inline BLAS mutations decide whether this slot needs a full BUILD.
                // Graphics-timeline completion guards TLAS reuse and retired terrain generations.
                // Entity BLASes are built inline below and merged into the per-frame TLAS. geomTableAddr
                // feeds the hit shader entity path (per-prim normal/tint) and motion vectors.
                // Dynamic lights run first: this frame's selected emitters assign the per-entity hardware
                // shadow-group exclusion bits and active-emitter flags consumed by the entity TLAS build.
                DynamicLight[] dynamicLights = RtDynamicLights.INSTANCE.collectFrame(
                        terrain, camX, camY, camZ, frameCounter);
                RtEntities.FrameEntities fe = RtEntities.INSTANCE.beginFrame(ctx, terrain.staticInstances(),
                        terrain.blockX, terrain.blockY, terrain.blockZ, camX, camY, camZ, frameProjection, frameViewRotation);
                frameEntities = fe;
                // Block-breaking overlay: resolves each destroy-stage RenderType's texture into the
                // SAME bindless entity-texture array (destroy_stage_N.png is a standalone Sampler0 texture,
                // not a block-atlas sprite — see ModelBakery.BREAKING_LOCATIONS/DESTROY_TYPES), so any newly
                // resolved slot rides along with the uploadPending() call right below.
                BreakEntry[] breaking = breakingEntries(terrain);
                int worldSeaLevel = level != null ? level.getSeaLevel() : 63;
                float volumetricStrength = CausticaConfig.Rt.Visuals.VOLUMETRIC_FOG.value()
                        ? CausticaConfig.Rt.Visuals.VOLUMETRIC_INTENSITY.value() : 0.0f;
                float msGgxStrength = CausticaConfig.Rt.Visuals.MULTISCATTER_GGX.value() ? 1.0f : 0.0f;
                Float4 visualParams0 = new Float4(
                        volumetricStrength,
                        CausticaConfig.Rt.DynamicLights.MAX_DISTANCE.value(),
                        CausticaConfig.Rt.Visuals.CAUSTICS_INTENSITY.value(),
                        msGgxStrength);
                Float4 visualParams1 = new Float4(
                        CausticaConfig.Rt.Visuals.HAZE_DENSITY.value(),
                        CausticaConfig.Rt.Visuals.HAZE_HEIGHT_FALLOFF.value(),
                        (float) (worldSeaLevel - terrain.blockY),
                        CausticaConfig.Rt.Visuals.UNDERWATER_SCATTER.value());
                SkyPush sky = skyPush();
                RtLightSamplePool.Plan lightPlan = RtLightSamplePool.plan(CausticaConfig.Rt.Lights.PRESAMPLING.value(),
                        terrain.lightCount(), CausticaConfig.Rt.Lights.RIS_CANDIDATES.value(),
                        terrain.lightGridDimX(), terrain.lightGridDimY(), terrain.lightGridDimZ(),
                        camX - terrain.blockX, camY - terrain.blockY, camZ - terrain.blockZ,
                        terrain.lightGridOriginX(), terrain.lightGridOriginY(), terrain.lightGridOriginZ(), 16.0);
                if (lightPlan.active() && lightPresampling == null) lightPresampling = RtLightPresampling.create(ctx);
                long lightPoolAddress = lightPlan.active() ? lightPresampling.address() : 0L;
                new WorldPushData(
                        frameInvViewProj,
                        new Float3((float) (camX - terrain.blockX), (float) (camY - terrain.blockY),
                                (float) (camZ - terrain.blockZ)),
                        (int) frameCounter,
                        mvPushMatrix,
                        new Float3(mvCamDeltaX, mvCamDeltaY, mvCamDeltaZ),
                        spp(),
                        new Float2(jitterX, jitterY),
                        flags,
                        maxBounces(),
                        sky.celestial(),
                        sky.look0(),
                        sky.look1(),
                        sky.look2(),
                        sky.look3(),
                        sky.sunUv(),
                        sky.moonUv(),
                        waterParams,
                        waterAnchor,
                        mvCurProjView,
                        breaking.length,
                        breaking,
                        // RIS emitter NEE: candidate count (0 = emitter NEE off; the shader also requires
                        // lightCount > 0, so an empty buffer leaves only direct-hit emission). The 64-bit
                        // light buffer device addresses themselves live in the inline push-constant block.
                        new Float4(terrain.lightRebaseOffsetX(), terrain.lightRebaseOffsetY(),
                                terrain.lightRebaseOffsetZ(), terrain.lightInvGlobalPowerSum()),
                        new Float4(terrain.lightGridOriginX(), terrain.lightGridOriginY(), terrain.lightGridOriginZ(), 16f),
                        new Int4(terrain.lightGridDimX(), terrain.lightGridDimY(), terrain.lightGridDimZ(), 0),
                        new Int4(lightPlan.originX(), lightPlan.originY(), lightPlan.originZ(),
                                lightPlan.active() ? RtLightSamplePool.GLOBAL_SAMPLES : 0),
                        new Int4(lightPlan.dimX(), lightPlan.dimY(), lightPlan.dimZ(), RtLightSamplePool.LOCAL_SAMPLES),
                        terrain.lightCount(),
                        CausticaConfig.Rt.Lights.RIS_CANDIDATES.value(),
                        CausticaConfig.Rt.Lights.indirectRisCandidates(),
                        // Must be the SAME value the exposure resolve divides out this frame (it reads it
                        // from the same RtExposure accessor), or the two stop cancelling.
                        exposure.preExposure(),
                        dynamicLights.length,
                        dynamicLights,
                        visualParams0,
                        visualParams1
                ).write(push);
                pushBuf.flush(0L, WORLD_PUSH_SIZE);
                // Upload any entity textures registered this frame into the bindless set before the trace.
                RtEntityTextures.INSTANCE.uploadPending(active, atlasSampler(ctx));
                // Build the entity BLAS, the TLAS that references it and the terrain BLAS, then the trace.
                // Barriers separate each stage; the graphics-use timeline guards resource reuse.
                if (!fe.blas().isEmpty()) {
                    try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("entity.blasRecord")) {
                        RtAccel.recordBlasBuilds(ctx, cmd, fe.blas());
                    }
                    RtContext.memoryBarrier2(cmd, stack,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR);
                }
                try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.prepareTlas")) {
                    frameTlas = RtAccel.prepareTlas(ctx, fe.baseInstances(), terrain.staticInstancesRevision(),
                            fe.dynamicInstances(), tlasRing, !fe.blas().isEmpty(), graphicsUse, graphicsUseWaiter);
                }
                active.setTlas(frameTlas.accel, graphicsUse, graphicsUseWaiter);
                currentTlasHandle = frameTlas.accel.handle;
                try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.recordTlas")) {
                    RtAccel.recordTlasBuild(ctx, cmd, frameTlas);
                }

                // Push the BDA ring slot's address plus the small hot subset used directly by the shaders.
                // Recorded alongside the TLAS build before the combined barrier below so GPU sky-LUT/presample
                // compute work can overlap with TLAS construction instead of stalling behind ALL_COMMANDS.
                ByteBuffer pushConstants = stack.malloc(WorldPushConstantsData.BYTE_SIZE);
                new WorldPushConstantsData(pushBuf.deviceAddress, terrain.tableAddress(), fe.geomTableAddr(),
                        RtMaterialRegistry.INSTANCE.tableAddress(),
                        terrain.lightBufferAddress(), terrain.lightAliasBufferAddress(),
                        terrain.lightLocalAliasBufferAddress(), terrain.lightGridCellBufferAddress(),
                        terrain.lightGridSpanBufferAddress(), lightPoolAddress, continuationQueue.deviceAddress,
                        (int) frameCounter).write(pushConstants);
                if (lightPlan.active()) {
                    try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.lightPresample")) {
                        lightPresampling.record(cmd, pushBuf.deviceAddress, terrain.lightBufferAddress(),
                                terrain.lightAliasBufferAddress(), terrain.lightLocalAliasBufferAddress(),
                                terrain.lightGridCellBufferAddress(), terrain.lightGridSpanBufferAddress(),
                                (int) frameCounter, lightPlan.entryCount());
                    }
                }
                try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.skyLut")) {
                    skyStaticBaked = skyLut.record(cmd, pushBuf.deviceAddress);
                }
                RtContext.memoryBarrier2(cmd, stack,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_WRITE_BIT_KHR
                                | KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR
                                | KHRSynchronization2.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR
                                | KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR);

                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "world primary trace");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.tracePrimary")) {
                    active.trace(cmd, renderW, renderH, pushConstants, 0);
                }
                RtContext.memoryBarrier2(cmd, stack,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR);
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "world indirect trace");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.traceIndirect")) {
                    active.trace(cmd, renderW, renderH, pushConstants, 1);
                }
                if (rrReady) {
                    VulkanCommandEncoder.memoryBarrier(cmd, stack); // NGX DLSS-RR external compute boundary
                    try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "DLSS-RR evaluate");
                         RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.dlssRr")) {
                        rrDone = RtDlssRr.INSTANCE.evaluate(cmd.address(), output, gDepth, gMotion, gAlbedo,
                                gSpecAlbedo, gNormal, gSpecMotion, rrOutput, renderW, renderH, displayW, displayH,
                                -jitterX, -jitterY, frameViewRotation, frameProjection);
                    }
                    VulkanCommandEncoder.memoryBarrier(cmd, stack); // rrOutput visible to exposure/bloom/display
                }

                if (!rrDone) {
                    RtContext.memoryBarrier2(cmd, stack,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
                    try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "fallback upscale");
                         RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.upscale")) {
                        blitUpscale(cmd, stack, output, rrOutput);
                    }
                    RtContext.memoryBarrier2(cmd, stack,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR
                                    | KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR
                                    | KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR
                                    | KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR);
                }

                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "exposure");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.exposure")) {
                    exposure.record(ctx, cmd, stack, rrOutput, gDepth, gAlbedo);
                    exposure.recordStateReadback(cmd, stack);
                }
                // Manual exposure writes via vkCmdClearColorImage (CLEAR / ALL_TRANSFER), while auto
                // exposure writes via compute storage; cover both before bloom/display read exposureImage.
                RtContext.memoryBarrier2(cmd, stack,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR
                                | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR
                                | KHRSynchronization2.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR);

                RtLookPackage.Bloom bloom = LOOK.bloom();
                float effectiveBloomStrength = (bloom.strength()
                        * CausticaConfig.Rt.Visuals.BLOOM_SCALE.value()) / bloomLevels.length;
                if (effectiveBloomStrength > 0.0f) {
                    try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "bloom");
                         RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.bloom")) {
                        bloomPipeline.dispatch(cmd, bloomLevels,
                                bloom.thresholdSceneLinear(), bloom.softKneeFraction(), bloom.radius());
                    }
                }

                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "map RT to display");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.displayMap")) {
                    displayPipeline.dispatch(cmd, displayW, displayH, CausticaConfig.Rt.Hdr.enabled(),
                            sdrToneLut.size, CausticaConfig.Rt.Tonemap.GAMMA.value(), loadedHdrLutNits,
                            true, lookLut.size, effectiveBloomStrength,
                            CausticaConfig.Rt.Visuals.CONTRAST.value(),
                            CausticaConfig.Rt.Visuals.VIBRANCE.value(),
                            CausticaConfig.Rt.Visuals.SHARPNESS.value());
                }
                hdrWrittenThisFrame = CausticaConfig.Rt.Hdr.enabled();

                if (debugView != 0) {
                    RtContext.memoryBarrier2(cmd, stack,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                                    | KHRSynchronization2.VK_PIPELINE_STAGE_2_RAY_TRACING_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR,
                            KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
                            KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR
                                    | KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR);
                    try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "debug present");
                         RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.debugPresent")) {
                        debugPresentPipeline.dispatch(cmd, displayW, displayH, debugView,
                                CausticaConfig.Rt.Exposure.CENTER_WEIGHT_SIGMA.value(),
                                CausticaConfig.Rt.Exposure.CENTER_WEIGHT_FLOOR.value());
                    }
                    hdrWrittenThisFrame = false;
                }
                // Synchronize both displayImage compute writes (RAW) and any earlier vanilla color/transfer
                // writes to mainRenderTarget dstImage (WAW) before copying displayImage into dstImage.
                RtContext.memoryBarrier2(cmd, stack,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR
                                | KHRSynchronization2.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR
                                | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR,
                        KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR
                                | KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);

                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "copy composite to main target");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.copyOutput")) {
                    VK10.vkCmdCopyImage(cmd, displayImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                            dstImage, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, displayW, displayH));
                }
                VulkanCommandEncoder.memoryBarrier(cmd, stack);
            }
            if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer(rt composite) failed");
            }
            encoder.execute(cmd); // deferred into the frame's submission — correct for per-frame work
            executed = true;
            if (skyStaticBaked) {
                skyLut.acceptStaticLutBake();
            }
            RtAccel.acceptTlasBuild(frameTlas);
            // Do not attach a merely reserved token: failed recording may never signal it. Once execute succeeds,
            // every owner in this frame's manifest is protected through the final overlay consumer.
            RtEntities.INSTANCE.markGraphicsUse(frameEntities, graphicsUse);
            exposure.markStateReadbackUse(graphicsUse);
            rtRenderedThisFrame = true;
            exrSourceReady = true;
        } finally {
            if (!executed) {
                currentTlasHandle = 0L;
                try {
                    gpuExecutor.endGraphicsUse(encoder, graphicsUse);
                } finally {
                    pendingGraphicsUse = null;
                }
                if (frameEntities != null) {
                    // Unbuilt BLASes may already reside in persistent entity/BE slots; quiesce and purge them.
                    ctx.waitIdle();
                    RtEntities.INSTANCE.shutdown();
                }
            }
        }
    }

    /**
     * Block-breaking overlay: mirrors vanilla's {@code ClientLevel.destructionProgress()} (populated
     * by network packets, independent of the cancelled {@code LevelRenderer.render()}) into the push's
     * {@code breaking[]} list, so {@code closest_hit.rchit} can blend
     * the matching destroy-stage crack texture into a hit terrain block's albedo. Each block's own
     * destroy-stage texture ({@code minecraft:textures/block/destroy_stage_N.png}, resolved via
     * {@link ModelBakery#DESTROY_TYPES}) is a standalone {@code Sampler0} texture, not a block-atlas sprite,
     * so it rides the same bindless entity-texture array as entity textures ({@link RtEntityTextures}).
     */
    private BreakEntry[] breakingEntries(RtTerrain terrain) {
        BreakEntry[] result = new BreakEntry[WorldPushData.BREAKING_CAPACITY];
        int count = 0;
        var level = Minecraft.getInstance().level;
        if (level != null) {
            for (var entry : level.destructionProgress().long2ObjectEntrySet()) {
                if (count >= result.length) {
                    break;
                }
                var progresses = entry.getValue();
                if (progresses == null || progresses.isEmpty()) {
                    continue;
                }
                int stage = Mth.clamp(progresses.last().getProgress(), 0, 9);
                BlockPos pos = BlockPos.of(entry.getLongKey());
                int slot = RtEntityTextures.INSTANCE.slotFor(ModelBakery.DESTROY_TYPES.get(stage));
                result[count++] = new BreakEntry(new Int4(
                        pos.getX() - terrain.blockX,
                        pos.getY() - terrain.blockY,
                        pos.getZ() - terrain.blockZ,
                        slot));
            }
        }
        return count == result.length ? result : java.util.Arrays.copyOf(result, count);
    }

    private record SkyPush(Float4 celestial, Float4 look0, Float4 look1, Float4 look2, Float4 look3,
                           Float4 sunUv, Float4 moonUv) {}

    private record CelestialUv(Float4 sun, Float4 moon) {}

    /**
     * This frame's sky state: Minecraft's four eased celestial angles, its star brightness, the moon
     * phase, and the look package's sky constants. Nothing else.
     *
     * <p>Every direction, colour, level and atmospheric transmittance is derived in {@code sky.slang}
     * from these values, keeping atmospheric evaluation in one implementation.
     *
     * <p>The angles come from the camera's {@link EnvironmentAttributeProbe} rather than from the tick:
     * they are timeline tracks driven through a cubic-bezier ease, and a datapack can replace the
     * track outright, so the probe is the only source that stays correct for a custom dimension.
     *
     * <p>The sky-view LUT's viewer altitude tracks the camera's real world height above sea level, not
     * the look package's fixed reference altitude: a build-limit mod or a rocket/space mod climbing
     * toward the 100 km shell should see the atmosphere actually thin out. The block-to-km scale is
     * exaggerated 10x (100 blocks = 1 km, not the literal 1000) — vanilla's build range is under half a
     * real km, which would put the whole playable height range within a rounding error of one LUT texel
     * row; at 100:1 the same climb is a few km, enough to see the horizon and zenith actually shift.
     * Clamped to [0, 99] km so an absurd Y (or one beyond the modelled 100 km shell) degrades to the
     * shell edge instead of an LUT sample outside its baked domain. The shader applies its own lower
     * floor — see {@code sky.MIN_VIEWER_ALTITUDE_KM}, which is set by what fp32 can resolve at planet
     * radius, not by anything visual — so zero here is safe and means "at or below sea level".
     */
    private SkyPush skyPush() {
        Minecraft mc = Minecraft.getInstance();
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        var probe = mc.gameRenderer.mainCamera().attributeProbe();
        int seaLevel = mc.level != null ? mc.level.getSeaLevel() : 0;
        float viewerAltitudeKm = Math.clamp((float) ((camY - seaLevel) / 100.0), 0.0f, 99.0f);
        float toRadians = (float) (Math.PI / 180.0);
        float sunAngle = probe.getValue(EnvironmentAttributes.SUN_ANGLE, partial) * toRadians;
        float moonAngle = probe.getValue(EnvironmentAttributes.MOON_ANGLE, partial) * toRadians;
        // Stars use Minecraft's own celestial rotation and brightness (the values vanilla's SkyRenderer
        // uses), so the field wheels about the celestial pole tied to world time and fades in and out at
        // dusk/dawn exactly like vanilla's.
        float starAngle = probe.getValue(EnvironmentAttributes.STAR_ANGLE, partial) * toRadians;
        float starBrightness = probe.getValue(EnvironmentAttributes.STAR_BRIGHTNESS, partial);
        float moonPhase = probe.getValue(EnvironmentAttributes.MOON_PHASE, partial).index(); // 0 full .. 4 new

        RtLookPackage.Sky sky = LOOK.sky();
        RtLookPackage.Lighting lighting = LOOK.lighting();
        CelestialUv uv = celestialUv(moonPhase);
        return new SkyPush(
                new Float4(sunAngle, moonAngle, starAngle, starBrightness),
                new Float4(lighting.sunIlluminanceLux(), lighting.moonIlluminanceLux(),
                        lighting.nightAirglowLuminanceCdM2(), lighting.starLuminanceCdM2()),
                new Float4(sky.sunNoonSouthTiltDegrees() * toRadians,
                        sky.sunAngularRadiusDegrees() * toRadians,
                        sky.moonAngularRadiusDegrees() * toRadians,
                        lighting.moonPhaseFixedFraction()),
                new Float4(sky.sunDiscHalfAngleDegrees() * toRadians,
                        sky.moonDiscHalfAngleDegrees() * toRadians,
                        viewerAltitudeKm, moonPhase),
                new Float4(sky.groundAlbedo(), sky.horizonSoftenDegrees() * toRadians, 0f, 0f),
                uv.sun(),
                uv.moon());
    }

    /**
     * Push the celestials-atlas UV rects (u0,v0,u1,v1) for the sun sprite and the current moon-phase
     * sprite, so {@code sky.rmiss} can sample the real vanilla textures on the discs. Atlas-not-ready (early
     * boot / no resources) leaves full-range UVs and the shader's block-atlas fallback covers it.
     */
    private CelestialUv celestialUv(float moonPhaseIndex) {
        if (celestialUvAtlasHandle == 0L) {
            long celView = celestialsAtlasView();
            if (celView != 0L) {
                if (worldPipeline != null && worldPipeline.hasSkyAtlas() && atlasSampler != 0L) {
                    RtContext ctx = RtContext.currentOrNull();
                    if (ctx != null) {
                        ctx.waitIdle();
                    }
                    worldPipeline.setSkyAtlas(celView, atlasSampler);
                }
                setCelestialUvAtlas(celView);
            }
        }
        int phase = Math.clamp((int) moonPhaseIndex, 0, MOON_IDS.length - 1);
        if (phase != celestialUvMoonPhase) {
            refreshCelestialUvCache(phase);
        }
        return new CelestialUv(
                new Float4(sunU0, sunV0, sunU1, sunV1),
                new Float4(moonU0, moonV0, moonU1, moonV1));
    }

    private void setCelestialUvAtlas(long atlasHandle) {
        if (celestialUvAtlasHandle == atlasHandle) {
            return;
        }
        celestialUvAtlasHandle = atlasHandle;
        celestialUvMoonPhase = -1;
        sunU0 = 0f; sunV0 = 0f; sunU1 = 1f; sunV1 = 1f;
        moonU0 = 0f; moonV0 = 0f; moonU1 = 1f; moonV1 = 1f;
    }

    private void refreshCelestialUvCache(int moonPhase) {
        sunU0 = 0f; sunV0 = 0f; sunU1 = 1f; sunV1 = 1f;
        moonU0 = 0f; moonV0 = 0f; moonU1 = 1f; moonV1 = 1f;
        try {
            if (celestialUvAtlasHandle != 0L) {
                TextureAtlas atlas = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.CELESTIALS);
                TextureAtlasSprite sun = atlas.getSprite(SUN_ID);
                sunU0 = sun.getU0(); sunV0 = sun.getV0(); sunU1 = sun.getU1(); sunV1 = sun.getV1();
                TextureAtlasSprite moon = atlas.getSprite(MOON_IDS[moonPhase]);
                moonU0 = moon.getU0(); moonV0 = moon.getV0(); moonU1 = moon.getU1(); moonV1 = moon.getV1();
            }
        } catch (Exception ignored) {
            // celestials atlas not yet loaded — keep full-range UVs (fallback texture is the block atlas)
        }
        celestialUvMoonPhase = moonPhase;
    }

    private static Float4 linearAcesCgFromSrgb(double r, double g, double b, float w) {
        return linearAcesCgFromBt709(
                srgbToLinear(r), srgbToLinear(g), srgbToLinear(b), w);
    }

    /** OCIO cg-config-v4.0.0 ACES 2.0: Linear Rec.709 (sRGB)/D65 to ACEScg/AP1/D60. */
    private static Float4 linearAcesCgFromBt709(double r, double g, double b, float w) {
        return new Float4(
                (float) (0.61309743 * r + 0.33952314 * g + 0.04737945 * b),
                (float) (0.07019372 * r + 0.91635388 * g + 0.01345240 * b),
                (float) (0.02061559 * r + 0.10956977 * g + 0.86981463 * b),
                w);
    }

    private static double srgbToLinear(double value) {
        return value <= 0.04045 ? value / 12.92
                : Math.pow((value + 0.055) / 1.055, 2.4);
    }

    public void destroy() {
        // Teardown runs after the device is idle (CLIENT_STOPPING waits), so the TLAS ring's slots are no
        // longer in flight and can be freed immediately.
        tlasRing.destroy();
        if (lightPresampling != null) {
            lightPresampling.destroy();
            lightPresampling = null;
        }
        // Always tear the feature down: it may have been allocated while enabled and then disabled mid-session.
        RtDlssRr.INSTANCE.destroy();
        if (displayImage != null) {
            displayImage.destroy();
            displayImage = null;
        }
        if (hdrDisplayImage != null) {
            hdrDisplayImage.destroy();
            hdrDisplayImage = null;
        }
        destroyBloomLevels();
        if (fgHdrHudlessImage != null) {
            fgHdrHudlessImage.destroy();
            fgHdrHudlessImage = null;
        }
        if (fgHdrUiImage != null) {
            fgHdrUiImage.destroy();
            fgHdrUiImage = null;
        }
        RtWorldOverlay.INSTANCE.destroy(); // overlay features/pipelines/scratch live on the same device lifetime
        if (output != null) {
            output.destroy();
            output = null;
        }
        if (continuationQueue != null) {
            continuationQueue.destroy();
            continuationQueue = null;
        }
        destroyGuideImages();
        exposure.destroy();
        if (displayPipeline != null) {
            displayPipeline.destroy();
            displayPipeline = null;
        }
        if (bloomPipeline != null) {
            bloomPipeline.destroy();
            bloomPipeline = null;
        }
        if (skyLut != null) {
            skyLut.destroy();
            skyLut = null;
        }
        if (debugPresentPipeline != null) {
            debugPresentPipeline.destroy();
            debugPresentPipeline = null;
        }
        if (sdrToneLut != null) {
            sdrToneLut.destroy();
            sdrToneLut = null;
        }
        if (hdrToneLut != null) {
            hdrToneLut.destroy();
            hdrToneLut = null;
        }
        if (lookLut != null) {
            lookLut.destroy();
            lookLut = null;
        }
        loadedHdrLutNits = -1;
        if (hdrCompositePipeline != null) {
            hdrCompositePipeline.destroy();
            hdrCompositePipeline = null;
        }
        if (hdrUiSampler != 0L) {
            RtContext hdrCtx = RtContext.currentOrNull();
            if (hdrCtx != null) {
                VK10.vkDestroySampler(hdrCtx.vk(), hdrUiSampler, null);
            }
            hdrUiSampler = 0L;
        }
        if (sdrPresentPipeline != null) {
            sdrPresentPipeline.destroy();
            sdrPresentPipeline = null;
        }
        if (sdrPresentImage != null) {
            sdrPresentImage.destroy();
            sdrPresentImage = null;
        }
        for (RtImage img : fgInterp) {
            if (img != null) {
                img.destroy();
            }
        }
        fgInterp = new RtImage[0];
        fgInterpW = -1;
        fgInterpH = -1;
        fgInterpFormat = Integer.MIN_VALUE;
        if (worldPipeline != null) {
            worldPipeline.destroy();
            worldPipeline = null;
        }
        bindlessTextureCapacity = 0;
        materialBindingsReady = false;
        materialEpochTraceGate = false;
        RtMaterialRegistry.INSTANCE.destroy();
        RtDynamicLights.INSTANCE.reset();
        if (pushRing != null) {
            for (PushSlot slot : pushRing) {
                if (slot != null) {
                    slot.buffer.destroy();
                }
            }
            pushRing = null;
        }
        if (atlasSampler != 0L) {
            RtContext ctx = RtContext.currentOrNull();
            if (ctx != null) {
                VK10.vkDestroySampler(ctx.vk(), atlasSampler, null);
            }
            atlasSampler = 0L;
        }
        frameCaptured = false;
        rtRenderedThisFrame = false;
        exrSourceReady = false;
        hdrWrittenThisFrame = false;
        pendingGraphicsUse = null;
        currentTlasHandle = 0L;
        reloadInProgress = false;
    }

    private long atlasSampler(RtContext ctx) {
        if (atlasSampler == 0L) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                boolean aniso = RtDeviceBringup.samplerAnisotropyEnabled()
                        && RtDeviceBringup.maxSamplerAnisotropy() > 1.0f;
                VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                        .magFilter(VK10.VK_FILTER_NEAREST).minFilter(VK10.VK_FILTER_NEAREST)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .anisotropyEnable(aniso)
                        .maxAnisotropy(aniso ? RtDeviceBringup.maxSamplerAnisotropy() : 1.0f)
                        .minLod(0f).maxLod(16f);
                LongBuffer p = stack.mallocLong(1);
                if (VK10.vkCreateSampler(ctx.vk(), sci, null, p) != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateSampler(block atlas) failed");
                }
                atlasSampler = p.get(0);
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, atlasSampler, "block atlas sampler");
            }
        }
        return atlasSampler;
    }

    private static long blockAlbedoAtlasView() {
        GpuTextureView view = Minecraft.getInstance().getTextureManager()
                .getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
        return vkImageView(view);
    }

    private static long vkImageView(GpuTextureView view) {
        if (view instanceof VulkanGpuTextureView vulkanView) {
            return vulkanView.vkImageView();
        }
        throw new IllegalStateException("cannot resolve VkImageView for " + view);
    }

    private static long vkImage(GpuTexture texture) {
        if (texture instanceof VulkanGpuTexture vulkanTexture) {
            return vulkanTexture.vkImage();
        }
        throw new IllegalStateException("cannot resolve VkImage for " + texture);
    }

    private static VkImageCopy.Buffer copyRegion(MemoryStack stack, int width, int height) {
        VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
        region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).extent().set(width, height, 1);
        return region;
    }

    /** Whether the HDR present path (HDR image + combined UI -> PQ swapchain) should replace the vanilla SDR blit. */
    public boolean isHdrPresentActive() {
        return CausticaConfig.Rt.Hdr.enabled()
                && hdrWrittenThisFrame
                && hdrDisplayImage != null;
    }

    /**
     * DLSS-FG: the PQ-encoded HDR backbuffer (view/image), valid only right after {@link #presentHdr} has run
     * this frame (it's the same image {@code presentHdr} just composited UI into and blitted to the
     * swapchain) — used as the interpolation source for HDR frame generation instead of the SDR main target.
     * Already display-ready PQ, so it's fed to DLSSG directly with no extra encode step. 0 if HDR isn't
     * active this frame.
     */
    public long hdrBackbufferView() {
        return hdrDisplayImage != null ? hdrDisplayImage.view : 0L;
    }

    public long hdrBackbufferImage() {
        return hdrDisplayImage != null ? hdrDisplayImage.image : 0L;
    }

    public int hdrBackbufferWidth() {
        return hdrDisplayImage != null ? hdrDisplayImage.width : 0;
    }

    public int hdrBackbufferHeight() {
        return hdrDisplayImage != null ? hdrDisplayImage.height : 0;
    }

    /**
     * Blit this frame's PQ-encoded HDR image straight into the swapchain image, replacing Minecraft's SDR
     * blit. Replicates {@code VulkanGpuSurface.blitFromTexture}'s barrier + acquire-wait/present-signal
     * sequence with the HDR {@link RtImage} as the (GENERAL-layout) source; an added memory barrier makes the
     * display-compute writes visible to the blit read. The SDR main target is bypassed; the combined UI image
     * is blended over the HDR image here at paper white before the swapchain blit. The magic stage/access
     * values mirror vanilla {@code blitFromTexture} exactly. Y is flipped to match the vanilla swapchain blit.
     */
    public void presentHdr(VulkanCommandEncoder enc, long swapchainImage, int swapW, int swapH, long acquireSem, long presentSem) {
        RtImage src = hdrDisplayImage;
        int copyW = Math.min(swapW, src.width);
        int copyH = Math.min(swapH, src.height);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();

            if (RtDlssFg.enabled()) {
                captureFgHdrHudless(cmd, stack, src);
            }
            boolean segmented = RtGuiBlend.segmented();
            if (RtUiOverlay.pendingHdrComposite()) {
                recordHdrGuiLayer(cmd, stack, RtGuiBlend.Mode.OVER, !segmented);
                RtUiOverlay.markConsumed();
            }
            if (segmented && fgHdrHudlessCaptured
                    && hdrCompositePipeline != null && fgHdrUiImage != null) {
                // Resolve against the original world, rather than the background of only the last layer.
                hdrCompositePipeline.setImages(1, src.view, fgHdrHudlessImage.view, fgHdrUiImage.view,
                        RtGuiBlend.coverageView(), hdrUiSampler);
                VulkanCommandEncoder.memoryBarrier(cmd, stack);
                hdrCompositePipeline.dispatch(cmd, 1, src.width, src.height, CausticaConfig.Rt.Hdr.uiNits(), 5);
                VulkanCommandEncoder.memoryBarrier(cmd, stack);
                fgHdrUiReady = true;
            }
            // Swapchain UNDEFINED -> TRANSFER_DST: srcStageMask chains with the acquireSem wait stage.
            VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toDst.get(0).srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                    .srcAccessMask(0L)
                    .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                    .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            srcVis.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(4096L).dstAccessMask(2048L);
            VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

            // Blit HDR (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).srcOffsets(1).set(copyW, copyH, 1); // srcOffsets[0] = (0,0,0) from calloc
            region.get(0).dstOffsets(0).set(0, copyH, 0);
            region.get(0).dstOffsets(1).set(copyW, 0, 1);
            VK10.vkCmdBlitImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR (1000001002).
            VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toPresent.get(0).srcStageMask(4096L).srcAccessMask(4096L).dstStageMask(65536L).dstAccessMask(0L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(1000001002)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem2.get(0).srcStageMask(4096L).srcAccessMask(2048L).dstStageMask(65536L).dstAccessMask(98304L);
            VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);

            if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer(hdr present) failed");
            }
            enc.waitSemaphore(acquireSem, 0L, 65536L);
            enc.execute(cmd);
            enc.signalSemaphore(presentSem, 0L, 4096L);
        }
    }

    /** Composite one ordered GUI layer before subsequent GUI draws read the destination. */
    public void compositeHdrGuiLayer(RtGuiBlend.Mode mode) {
        if (!isHdrPresentActive()) return;
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice()
                .createCommandEncoder()).caustica$getBackend();
        VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (RtDlssFg.enabled()) captureFgHdrHudless(cmd, stack, hdrDisplayImage);
            recordHdrGuiLayer(cmd, stack, mode, false);
        }
        RtContext.check(VK10.vkEndCommandBuffer(cmd), "vkEndCommandBuffer(HDR GUI layer)");
        encoder.execute(cmd);
    }

    private void recordHdrGuiLayer(VkCommandBuffer cmd, MemoryStack stack, RtGuiBlend.Mode mode, boolean singlePass) {
        ensureHdrUiResources();
        RtContext ctx = RtContext.currentOrNull();
        if (hdrCompositePipeline == null || ctx == null) return;
        if (fgHdrUiImage == null || fgHdrUiImage.width != hdrDisplayImage.width || fgHdrUiImage.height != hdrDisplayImage.height) {
            if (fgHdrUiImage != null) {
                ctx.waitIdle();
                fgHdrUiImage.destroy();
                fgHdrUiImage = null;
            }
            fgHdrUiImage = ctx.createStorageImage(hdrDisplayImage.width, hdrDisplayImage.height,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "FG HDR resolved UI");
        }
        long overlayView = RtUiOverlay.overlayColorView();
        // Single-pass non-segmented OVER uses slot 2 and sets SINGLE_PASS_FLAG so transparent pixels
        // zero resolvedUiImage without sampling coverageImage and without rebinding slot 0.
        int slot = singlePass ? 2 : 0;
        long coverageView = singlePass ? overlayView : RtGuiBlend.coverageViewOr(overlayView);
        int encodedMode = singlePass ? (mode.id() | RtHdrCompositePipeline.SINGLE_PASS_FLAG) : mode.id();
        hdrCompositePipeline.setImages(slot, hdrDisplayImage.view, overlayView, fgHdrUiImage.view,
                coverageView, hdrUiSampler);
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
        hdrCompositePipeline.dispatch(cmd, slot, hdrDisplayImage.width, hdrDisplayImage.height,
                CausticaConfig.Rt.Hdr.uiNits(), encodedMode);
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
        if (singlePass) {
            fgHdrUiReady = true;
        }
    }

    /** Lazily create the HDR UI-composite compute pipeline + its nearest/clamp sampler (first HDR present). */
    private void ensureHdrUiResources() {
        if (hdrCompositePipeline != null) {
            return;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null || !ensureUiSampler(ctx)) {
            return;
        }
        hdrCompositePipeline = RtHdrCompositePipeline.create(ctx);
    }

    /** Ensure the shared nearest/clamp sampler used to sample SDR/overlay targets in the present compute. */
    private boolean ensureUiSampler(RtContext ctx) {
        if (hdrUiSampler != 0L) {
            return true;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK10.VK_FILTER_NEAREST).minFilter(VK10.VK_FILTER_NEAREST)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            var p = stack.mallocLong(1);
            if (VK10.vkCreateSampler(ctx.vk(), sci, null, p) != VK10.VK_SUCCESS) {
                return false;
            }
            hdrUiSampler = p.get(0);
        }
        return true;
    }

    /**
     * Whether a non-RT frame (menu, title panorama, loading screen) should be SDR-&gt;PQ converted for
     * present instead of vanilla's raw SDR blit. True when the PQ swapchain is active, RT is enabled
     * and ready, and this frame did not produce an HDR image ({@link #isHdrPresentActive()} false).
     */
    public boolean isPqSdrPresentActive() {
        return CausticaConfig.Rt.Hdr.swapchainPqActive()
                && RtComposite.enabled()
                && RtDeviceBringup.isRtReady()
                && !isHdrPresentActive();
    }

    /**
     * Present a non-RT (menu/loading) frame to the PQ swapchain: convert the SDR main target (sRGB-encoded
     * rgba8, GENERAL layout, already holding the composited panorama + UI) to PQ-encoded at paper white via
     * a compute pass into {@link #sdrPresentImage}, then blit that into the swapchain. Mirrors
     * {@link #presentHdr} barrier-for-barrier; returns false (keep vanilla SDR blit) if resources are
     * unavailable.
     */
    public boolean presentSdrToPq(VulkanCommandEncoder enc, long swapchainImage, int swapW, int swapH,
            long sdrMainView, long acquireSem, long presentSem) {
        if (sdrMainView == 0L || failed || !RtComposite.enabled() || !RtDeviceBringup.isRtReady()) {
            return false;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null || !ensureUiSampler(ctx)) {
            return false;
        }
        if (sdrPresentPipeline == null) {
            sdrPresentPipeline = RtSdrPresentPipeline.create(ctx);
        }
        if (sdrPresentImage == null || sdrPresentImage.width != swapW || sdrPresentImage.height != swapH) {
            if (sdrPresentImage != null) {
                ctx.waitIdle();
                sdrPresentImage.destroy();
                sdrPresentImage = null;
            }
            sdrPresentImage = ctx.createStorageImage(swapW, swapH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT SDR->PQ present image " + swapW + "x" + swapH);
        }
        RtImage dst = sdrPresentImage;
        int copyW = Math.min(swapW, dst.width);
        int copyH = Math.min(swapH, dst.height);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();

            // Make the prior GUI/overlay writes to the SDR main target visible to the compute sample.
            VkMemoryBarrier2.Buffer pre = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            pre.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(2048L).dstAccessMask(98304L);
            VkDependencyInfo preDep = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(pre);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, preDep);

            sdrPresentPipeline.setImages(dst.view, sdrMainView, hdrUiSampler);
            sdrPresentPipeline.dispatch(cmd, dst.width, dst.height, CausticaConfig.Rt.Hdr.uiNits());

            // Swapchain UNDEFINED -> TRANSFER_DST: srcStageMask chains with the acquireSem wait stage.
            VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toDst.get(0).srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                    .srcAccessMask(0L)
                    .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                    .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            srcVis.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(4096L).dstAccessMask(2048L);
            VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

            // Blit converted PQ image (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).srcOffsets(1).set(copyW, copyH, 1); // srcOffsets[0] = (0,0,0) from calloc
            region.get(0).dstOffsets(0).set(0, copyH, 0);
            region.get(0).dstOffsets(1).set(copyW, 0, 1);
            VK10.vkCmdBlitImage(cmd, dst.image, VK10.VK_IMAGE_LAYOUT_GENERAL, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR (1000001002).
            VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toPresent.get(0).srcStageMask(4096L).srcAccessMask(4096L).dstStageMask(65536L).dstAccessMask(0L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(1000001002)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem2.get(0).srcStageMask(4096L).srcAccessMask(2048L).dstStageMask(65536L).dstAccessMask(98304L);
            VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);

            if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer(sdr present) failed");
            }
            enc.waitSemaphore(acquireSem, 0L, 65536L);
            enc.execute(cmd);
            enc.signalSemaphore(presentSem, 0L, 4096L);
        }
        return true;
    }

    /**
     * Linear-filtered blit of the full render-res image into the full display-res image. Used as the
     * non-RR / fallback upscale so display mapping always sees a display-res RT image; a no-op stretch when
     * the two are the same size (RR disabled -> render == display).
     */
    private static void blitUpscale(VkCommandBuffer cmd, MemoryStack stack, RtImage src, RtImage dst) {
        VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
        region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).srcOffsets(1).set(src.width, src.height, 1); // srcOffsets[0] zeroed by calloc
        region.get(0).dstOffsets(1).set(dst.width, dst.height, 1);
        VK10.vkCmdBlitImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                dst.image, VK10.VK_IMAGE_LAYOUT_GENERAL, region, VK10.VK_FILTER_LINEAR);
    }

    /** Preserve the SDR world before any ordinary or destination-dependent UI layer is composited. */
    public void captureFgHudless(RenderTarget main) {
        if (rtRenderedThisFrame && RtDlssFg.enabled() && RtUiOverlay.enabled()
                && main != null && main.getColorTexture() != null) {
            RtGuiBlend.captureSdrHudless(main);
        }
    }

    /** The first HDR UI operation captures the world; subsequent layers retain that original snapshot. */
    private void captureFgHdrHudless(VkCommandBuffer cmd, MemoryStack stack, RtImage src) {
        if (fgHdrHudlessCaptured) return;
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return;
        }
        if (fgHdrHudlessImage == null || fgHdrHudlessImage.width != src.width || fgHdrHudlessImage.height != src.height) {
            if (fgHdrHudlessImage != null) {
                ctx.waitIdle();
                fgHdrHudlessImage.destroy();
                fgHdrHudlessImage = null;
            }
            fgHdrHudlessImage = ctx.createStorageImage(src.width, src.height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "FG HDR hudless capture (PQ) " + src.width + "x" + src.height);
        }
        // Make composite()'s writes to hdrDisplayImage (an earlier submit this frame) visible to this copy;
        // the copy's write is then made visible to the UI-composite dispatch that follows (and to DLSSG's
        // read, in a later command buffer) by the same idiom.
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
        VK10.vkCmdCopyImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                fgHdrHudlessImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, src.width, src.height));
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
        fgHdrHudlessCaptured = true;
    }

    /**
     * DLSS Frame Generation: record the DLSSG evaluate for generated frame {@code index} of {@code count}
     * (backbuffer = the final frame; HW depth = {@code gDepth}; motion = {@code gMotion}) into Minecraft's
     * command encoder, returning the interpolated output image (backbuffer size) for {@link RtFramePresenter}
     * to blit into a generated swapchain image. On {@code index == 1} it ensures the feature (created in its
     * own synchronous submit), the per-index output images, and the jitter-free reprojection matrices.
     * Returns {@code null} (caller falls back to duplicating the real frame for this one frame, no session
     * impact) when there's simply no captured RT frame to interpolate from right now — routine and expected
     * on menu/loading/transition frames, since {@link RtFramePresenter#isActive} only gates on being in a
     * world, not on RT having actually produced a frame this tick. Throws instead for failures that should
     * never happen once RT is actively producing frames (DLSSG feature creation failing, an out-of-range
     * index, the evaluate itself failing) — the caller treats those as fatal and disables FG for the
     * session, same as any other FG present-record failure, rather than silently degrading to duplicated
     * (non-interpolated) frames forever with no visible sign anything is wrong. Reprojection matrices
     * include both camera rotation and camera translation ({@code mvCamDelta}); sub-pixel jitter is passed
     * separately via {@code jitterOffset} so the matrices remain jitter-free.
     *
     * <p>{@code hdrBackbuffer} selects the HDR path. Per the DLSS-FG programming guide's HDR section, scRGB is
     * explicitly unsupported as a DLSS-FG input ("not suitable as inputs to DLSS-FG" — it wants a
     * display-ready, EOTF-encoded [0,1] signal, recommending HDR10/ST.2084) — since the renderer's whole HDR
     * pipeline is natively PQ-encoded, every image fed to {@code RtDlssFg.evaluate} in HDR mode is already in
     * that format. HDR UI is resolved into a premultiplied PQ layer against this frame's preserved
     * PQ hudless image, so NGX receives a backbuffer, hudless and UI triplet in the same encoded space.
     */
    public RtImage fgInterpolate(VulkanCommandEncoder enc, long backbufferView, long backbufferImage,
            int swapW, int swapH, int index, int count, boolean hdrBackbuffer) {
        if (failed || !rtRenderedThisFrame || gDepth == null || gMotion == null || !frameCaptured) {
            fgReset = true;
            return null;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return null;
        }
        final int fmt = hdrBackbuffer ? VK10.VK_FORMAT_R16G16B16A16_SFLOAT : VK10.VK_FORMAT_R8G8B8A8_UNORM;
        if (index == 1) {
            if (!ensureFgFeature(ctx, swapW, swapH, renderW, renderH, fmt)) {
                throw new IllegalStateException("DLSSG feature not ready (ensureFgFeature failed)");
            }
            ensureFgInterp(ctx, count, swapW, swapH, fmt);
            fgClipToView.set(frameProjection).invert();
            // Current camera-relative point p_cur maps to previous camera-relative p_prev = p_cur + camDelta.
            // Both matrices are built from the unjittered view-projections; updateMotion() has already
            // advanced mvPrevProjView to the current frame, so the previous view-projection is mvPushMatrix.
            fgMatTmp.set(mvCurProjView).invert();
            fgClipToPrev.set(mvPushMatrix).translate(mvCamDeltaX, mvCamDeltaY, mvCamDeltaZ).mul(fgMatTmp);
            fgMatTmp.set(mvPushMatrix).invert();
            fgPrevToClip.set(mvCurProjView).translate(-mvCamDeltaX, -mvCamDeltaY, -mvCamDeltaZ).mul(fgMatTmp);
        }
        if (index < 1 || index > fgInterp.length || fgInterp[index - 1] == null) {
            throw new IllegalStateException(
                    "fgInterpolate index " + index + " out of range for fgInterp[" + fgInterp.length + "]");
        }
        RtImage out = fgInterp[index - 1];
        // Only feed hudless/ui when they exist AND match this frame's backbuffer size — a stale or mismatched
        // size (e.g. mid-resize) is worse than skipping, so fall back to 0/0/0 (DLSSG just does without).
        RtGuiBlend.Image sdrHudless = RtGuiBlend.sdrHudless(swapW, swapH);
        boolean hudlessReady = hdrBackbuffer
                ? fgHdrHudlessCaptured && fgHdrHudlessImage != null
                    && fgHdrHudlessImage.width == swapW && fgHdrHudlessImage.height == swapH
                : sdrHudless != null;
        long hudlessView = !hudlessReady ? 0L : hdrBackbuffer ? fgHdrHudlessImage.view : sdrHudless.view();
        long hudlessImg = !hudlessReady ? 0L : hdrBackbuffer ? fgHdrHudlessImage.image : sdrHudless.image();
        int hudlessFmt = hdrBackbuffer ? VK10.VK_FORMAT_R16G16B16A16_SFLOAT : VK10.VK_FORMAT_R8G8B8A8_UNORM;
        RtGuiBlend.Image sdrResolved = RtGuiBlend.resolvedSdrUi(swapW, swapH);
        boolean hdrUiReady = hdrBackbuffer && fgHdrUiReady && fgHdrUiImage != null
                && fgHdrUiImage.width == swapW && fgHdrUiImage.height == swapH;
        boolean overlayReady = RtUiOverlay.populatedThisFrame()
                && RtUiOverlay.overlayWidth() == swapW && RtUiOverlay.overlayHeight() == swapH
                && RtUiOverlay.overlayColorView() != 0L && RtUiOverlay.overlayColorImage() != 0L;
        boolean uiReady = hudlessReady && (hdrBackbuffer ? hdrUiReady : (sdrResolved != null || overlayReady));
        long uiView = !uiReady ? 0L : hdrBackbuffer ? fgHdrUiImage.view
                : sdrResolved != null ? sdrResolved.view() : RtUiOverlay.overlayColorView();
        long uiImg = !uiReady ? 0L : hdrBackbuffer ? fgHdrUiImage.image
                : sdrResolved != null ? sdrResolved.image() : RtUiOverlay.overlayColorImage();

        float fgJitterX = renderW > 0 ? (-2.0f * frameJitterX / renderW) : 0.0f;
        float fgJitterY = renderH > 0 ? (-2.0f * frameJitterY / renderH) : 0.0f;
        // gMotion stores render-pixel deltas (prevPx - curPx); DLSS-G normalizes MVs into [-1, 1] UV deltas.
        float fgMvScaleX = RtDlssFg.pixelToNormalizedMotionScale(renderW);
        float fgMvScaleY = RtDlssFg.pixelToNormalizedMotionScale(renderH);

        VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
        boolean ok = RtDlssFg.INSTANCE.evaluate(cmd.address(),
                backbufferView, backbufferImage, fmt,
                gDepth.view, gDepth.image, VK10.VK_FORMAT_R32_SFLOAT,
                gMotion.view, gMotion.image, VK10.VK_FORMAT_R16G16_SFLOAT,
                hudlessView, hudlessImg, hudlessReady ? hudlessFmt : 0,
                uiView, uiImg, uiReady ? hudlessFmt : 0,
                out.view, out.image, fmt,
                swapW, swapH, renderW, renderH, count, index, fgJitterX, fgJitterY, fgMvScaleX, fgMvScaleY,
                true /* depthInverted (reversed-Z) */, hdrBackbuffer /* colorBuffersHDR */,
                true /* cameraMotionIncluded (in mvecs) */, fgReset,
                frameProjection, fgClipToView, fgClipToPrev, fgPrevToClip);
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fg interpolate) failed");
        }
        if (index >= count) {
            fgReset = false;
        }
        if (!ok) {
            throw new IllegalStateException("ngxshim_evaluate_dlssg failed (RtDlssFg.evaluate returned false)");
        }
        enc.execute(cmd);
        return out;
    }

    private boolean ensureFgFeature(RtContext ctx, int w, int h, int rw, int rh, int fmt) {
        if (RtDlssFg.INSTANCE.featureReadyFor(w, h, rw, rh, fmt)) {
            return true;
        }
        // Create the feature in its own submit + wait (not folded into MC's frame submit).
        ctx.submitSync(c -> RtDlssFg.INSTANCE.ensureFeature(c.address(), w, h, rw, rh, fmt));
        fgReset = true; // fresh feature has no temporal history
        return RtDlssFg.INSTANCE.featureReadyFor(w, h, rw, rh, fmt);
    }

    private void ensureFgInterp(RtContext ctx, int count, int w, int h, int fmt) {
        if (fgInterp.length == count && fgInterpW == w && fgInterpH == h && fgInterpFormat == fmt) {
            boolean allPresent = true;
            for (RtImage img : fgInterp) {
                if (img == null) {
                    allPresent = false;
                    break;
                }
            }
            if (allPresent) {
                return;
            }
        }
        boolean hasExisting = false;
        for (RtImage img : fgInterp) {
            if (img != null) {
                hasExisting = true;
                break;
            }
        }
        if (hasExisting) {
            ctx.waitIdle();
        }
        for (RtImage img : fgInterp) {
            if (img != null) {
                img.destroy();
            }
        }
        fgInterp = new RtImage[0];
        fgInterpW = -1;
        fgInterpH = -1;
        fgInterpFormat = Integer.MIN_VALUE;

        RtImage[] created = new RtImage[count];
        try {
            for (int i = 0; i < count; i++) {
                created[i] = ctx.createStorageImage(w, h, fmt, "FG interp " + i + " " + w + "x" + h);
            }
        } catch (Throwable t) {
            for (RtImage img : created) {
                if (img != null) {
                    img.destroy();
                }
            }
            throw t;
        }
        fgInterp = created;
        fgInterpW = w;
        fgInterpH = h;
        fgInterpFormat = fmt;
    }
}
