package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.compat.AtlasSpriteFinder;
import dev.comfyfluffy.caustica.mixin.ModelPartAccessor;
import dev.comfyfluffy.caustica.mixin.RenderSetupAccessor;
import dev.comfyfluffy.caustica.mixin.RenderTypeAccessor;
import dev.comfyfluffy.caustica.compat.VanillaModelQuads;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos;
import net.minecraft.data.AtlasIds;
import net.minecraft.network.chat.Component;
import net.minecraft.util.ARGB;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import dev.comfyfluffy.caustica.rt.light.RtDynamicLights;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.util.RandomSource;
import net.neoforged.neoforge.client.extensions.common.IClientBlockExtensions;
import net.neoforged.neoforge.client.model.quad.BakedColors;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;

import java.util.List;
import java.util.function.Predicate;

/**
 * A {@link SubmitNodeCollector} that intercepts supported entity submissions and renders them straight
 * into an {@link RtEntityCapture}, reusing vanilla's posing and animation. Models, items, blocks, text,
 * custom quads, and line primitives are captured; screen-space effects and debug geometry are ignored.
 *
 * <p>Driven once per entity per frame: {@link #begin} sets the capture, then {@code
 * EntityRenderDispatcher.submit} fans out into {@code submitModel} here. Reused across entities.
 */
public final class RtEntityCollector implements SubmitNodeCollector {
    private final VanillaModelQuads.Emitter modelQuads = new VanillaModelQuads.Emitter();
    private final VanillaModelQuads.QuadSink blockQuadSink = this::addEmittedBlockQuad;

    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Predicate<Direction> NEVER_CULL = direction -> false;
    // Vanilla leash constants (LeashFeatureRenderer.LEASH_RENDER_STEPS / LEASH_WIDTH).
    private static final int LEASH_STEPS = 24;
    private static final float LEASH_WIDTH = 0.05f;
    // Shared all-zero UV quad for untextured geometry (leash/line ribbons on the white slot).
    private static final float[] ZERO_UV = new float[4];

    private RtEntityCapture capture;
    private boolean profileDynamicEntity;
    private final RtEntityCapture parityCapture = new RtEntityCapture();
    private final RtCuboidEmitter cuboidEmitter = new RtCuboidEmitter();
    // Synchronous context fields for contained and moving block models. Their callback reads these
    // fields below; the entity collector itself is render-thread confined.
    private Matrix4f emittedBlockPose;
    private BlockAndTintGetter emittedBlockView;
    private BlockState emittedBlockState;
    private BlockPos emittedBlockPos;
    private int[] emittedBlockTintLayers;
    private final IntArrayList emittedBlockDynamicTints = new IntArrayList(4);
    private boolean emittedBlockDynamicTintsLoaded;
    private float emittedBlockOffsetX, emittedBlockOffsetY, emittedBlockOffsetZ;
    private final RandomSource emittedBlockRandom = RandomSource.create();
    private static final int CACHED_ORDER_LIMIT = 16;
    private final OrderedView[] cachedOrders = createCachedOrders();
    private final RtTextVertexConsumer textVertexConsumer = new RtTextVertexConsumer();
    private final TextGlyphVisitor textGlyphVisitor = new TextGlyphVisitor();
    private final RtCustomQuadVertexConsumer customQuadVertexConsumer = new RtCustomQuadVertexConsumer();
    private final RtLineVertexConsumer lineVertexConsumer = new RtLineVertexConsumer();
    // Staging for baked-model quad vertices (addBakedModelQuad); reused across quads, single-threaded.
    private final float[] meshX = new float[4], meshY = new float[4], meshZ = new float[4];
    private final float[] meshU = new float[4], meshV = new float[4];
    private final Vector3f meshPos = new Vector3f();
    // Vanilla already computes the Glowing-effect outline colour (opaque team colour, or 0 when not
    // glowing) per submitModel call — see EntityRenderer.extractCommon's outlineColor. Every submitModel
    // call for one entity carries the same value, so the last non-zero one seen this entity is enough.
    private int outlineColor;
    // Per-entity item stacks used to resolve direct-hit self-emission on held/dropped luminous items.
    private ItemStack entityGroundStack;
    private ItemStack entityMainHandStack;
    private ItemStack entityRightHandStack;
    private ItemStack entityLeftHandStack;
    private ItemStack entityHeadStack;
    private boolean capturingLivingEntity;
    private BlockState entityBlockContext;
    private BlockState activeSubmittedItemState;
    private int activeSubmittedItemLight;

    private OrderedView[] createCachedOrders() {
        OrderedView[] views = new OrderedView[CACHED_ORDER_LIMIT];
        for (int i = 1; i < views.length; i++) {
            views[i] = new OrderedView(i);
        }
        return views;
    }

    /**
     * Point the collector at the capture buffer for the next {@code dispatcher.submit}, resetting the
     * outline colour for the entity about to be captured. The end-of-entity {@code begin(null)} detach
     * call must NOT reset it — {@link RtEntities} reads {@link #outlineColor()} after that detach.
     */
    public void begin(RtEntityCapture capture, boolean profileDynamicEntity) {
        this.capture = capture;
        this.profileDynamicEntity = capture != null && profileDynamicEntity;
        this.entityGroundStack = null;
        this.entityMainHandStack = null;
        this.entityRightHandStack = null;
        this.entityLeftHandStack = null;
        this.entityHeadStack = null;
        this.capturingLivingEntity = false;
        this.entityBlockContext = null;
        this.activeSubmittedItemState = null;
        this.activeSubmittedItemLight = 0;
        if (capture != null) {
            this.outlineColor = 0;
        }
    }

    public void setGroundItemContext(ItemStack stack) {
        this.entityGroundStack = stack;
    }

    /** Block state rendered by a falling block or {@code Display.BlockDisplay} for this entity. */
    public void setEntityBlockContext(BlockState state) {
        this.entityBlockContext = state;
    }

    public void setLivingItemContext(ItemStack mainHand, ItemStack rightHand, ItemStack leftHand, ItemStack head) {
        this.capturingLivingEntity = true;
        this.entityMainHandStack = mainHand;
        this.entityRightHandStack = rightHand;
        this.entityLeftHandStack = leftHand;
        this.entityHeadStack = head;
    }

    /** This entity's Glowing-effect outline colour (opaque ARGB), or 0 if it isn't glowing. */
    public int outlineColor() {
        return outlineColor;
    }

    /** Release model/resource-pack-owned CPU caches after reload or RT shutdown. */
    public void clearCaches() {
        cuboidEmitter.clear();
    }

    @Override
    public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                int lightCoords, int overlayCoords, int tintedColor, UvMapping uvMapping,
                                int outlineColor) {
        submitModelWithOrder(0, model, state, poseStack, renderType, lightCoords, overlayCoords, tintedColor,
                uvMapping, outlineColor);
    }

    private <S> void submitModelWithOrder(int order, Model<? super S> model, S state, PoseStack poseStack,
                                          RenderType renderType, int lightCoords, int overlayCoords,
                                          int tintedColor, UvMapping uvMapping, int outlineColor) {
        TextureAtlasSprite sprite = uvMapping instanceof TextureAtlasSprite atlasSprite ? atlasSprite : null;
        if (capture == null) {
            return;
        }
        if (outlineColor != 0) {
            this.outlineColor = outlineColor;
        }
        // Vanilla gives the base-colour banner pass order 0 even though it is drawn after an uncoloured,
        // exactly coplanar cloth pass. Move every banner-pattern pass out one rank: base colour becomes 1,
        // and the explicitly ordered emblem layers become 2+. Otherwise the BVH can select white cloth.
        capture.currentOrder = order + (isBannerPattern(renderType) ? 1 : 0);
        if (profileDynamicEntity) {
            RtFrameStats.FRAME.count("entityModelSubmissions", 1);
        }
        long materialStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        boolean stochasticAlpha = isTranslucent(renderType);
        capture.currentAlphaBucket = alphaBucket(renderType);
        // Resolve this submission's texture to a bindless slot; the capture stamps it on every prim.
        // Block-entity models (chests/signs/beds) texture from an atlas SPRITE: use that atlas + remap
        // the ModelPart 0..1 UVs into the sprite's region. Mobs use a full texture (sprite == null).
        try {
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
            if (sprite != null) {
                capture.setUvRemap(sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1());
                if (TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
                    // A block entity drawing from the block atlas (rare) → reuse the terrain _s/_n atlases.
                    capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation());
                    setSpriteMaterial(sprite, stochasticAlpha);
                } else {
                    // Dedicated block-entity atlas: albedo remains atlas-bound, while the immutable
                    // canonical texels were pack-compiled. Appending the first-seen sprite header only
                    // records this atlas's UV rectangle; it never mutates an existing material ID.
                    capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation());
                    capture.currentMaterialId = RtEntityTextures.entityPbr()
                            ? RtMaterialRegistry.INSTANCE.resolveEntitySprite(sprite, stochasticAlpha)
                            : RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
                }
            } else {
                // Mobs use full per-type textures. Their authored _s/_n maps were decoded into canonical
                // pages during resource-pack load, so capture stores only the stable material ID.
                capture.currentTexSlot = RtEntityTextures.INSTANCE.slotFor(renderType);
                capture.currentMaterialId = RtEntityTextures.INSTANCE.materialIdFor(renderType, stochasticAlpha);
                if (uvMapping == null) {
                    capture.clearUvRemap();
                } else {
                    capture.setUvRemap(uvMapping.getU(0), uvMapping.getV(0), uvMapping.getU(1), uvMapping.getV(1));
                }
            }
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.material", materialStart);
        }
        // Pose the model from its render state (idempotent re-pose; mirrors what the renderer does for
        // its feature layers), then render the posed parts into the capture. renderToBuffer applies the
        // PoseStack to every vertex/normal, so the capture receives world-/camera-relative geometry.
        long setupStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            model.setupAnim(state);
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.setupAnim", setupStart);
        }
        if (profileDynamicEntity && RtFrameStats.enabled()) {
            long metricsStart = RtFrameStats.FRAME.startStage();
            try {
                RtFrameStats.FRAME.count("entityCuboids", countVisibleCuboids(model.root()));
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.submit.metrics", metricsStart);
            }
        }
        int color = tintedColor == 0 ? -1 : tintedColor; // vanilla uses 0 as the no-tint sentinel in some submit paths
        int vertStart = capture.verts.size();
        int idxStart = capture.idx.size();
        int uvStart = capture.uvList.size();
        int primStart = capture.prim.size();
        RtCuboidEmitter.ModelTemplate directTemplate = cuboidEmitter.prepare(model);
        long directCubeCounts = 0L;
        try {
            long drawStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
            try {
                if (directTemplate != null) {
                    directCubeCounts = cuboidEmitter.emit(directTemplate, poseStack, capture, color);
                } else {
                    model.renderToBuffer(poseStack, capture, lightCoords, overlayCoords, color);
                    capture.finishStreamedVertices();
                }
            } finally {
                RtFrameStats.FRAME.endStage(directTemplate != null
                        ? "entity.capture.submit.modelDraw.direct"
                        : "entity.capture.submit.modelDraw.fallback", drawStart);
                RtFrameStats.FRAME.endStage("entity.capture.submit.modelDraw", drawStart);
            }
            int addedVertices = (capture.verts.size() - vertStart) / 3;
            int addedQuads = (capture.idx.size() - idxStart) / 6;
            if (profileDynamicEntity) {
                RtFrameStats.FRAME.count("entityModelVertices", addedVertices);
                RtFrameStats.FRAME.count("entityModelQuads", addedQuads);
                RtFrameStats.FRAME.count(directTemplate != null ? "entityDirectSubmissions" : "entityDirectFallbacks", 1);
                if (directTemplate != null) {
                    RtFrameStats.FRAME.count("entityDirectVertices", addedVertices);
                    RtFrameStats.FRAME.count("entityDirectQuads", addedQuads);
                    RtFrameStats.FRAME.count("entitySpecializedCuboids", directCubeCounts >>> 32);
                    RtFrameStats.FRAME.count("entityGenericCuboids", directCubeCounts & 0xffffffffL);
                }
            }

            if (CausticaConfig.Rt.Entities.CAPTURE_PARITY.value()) {
                parityCapture.reset(addedVertices);
                capture.copySubmissionStateTo(parityCapture);
                long parityStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
                try {
                    model.renderToBuffer(poseStack, parityCapture, lightCoords, overlayCoords, color);
                    parityCapture.finishStreamedVertices();
                    capture.assertSubmissionBitwiseIdentical(vertStart, idxStart, uvStart, primStart,
                            parityCapture, "model " + model.getClass().getName());
                    if (profileDynamicEntity) {
                        RtFrameStats.FRAME.count("entityParityChecks", 1);
                    }
                } finally {
                    RtFrameStats.FRAME.endStage("entity.capture.submit.parity", parityStart);
                }
            }
        } finally {
            // A sprite remap applies only to this submission; a later model/item path must not inherit it.
            capture.clearUvRemap();
        }
    }

    private static int countVisibleCuboids(ModelPart part) {
        if (!part.visible) {
            return 0;
        }
        ModelPartAccessor access = (ModelPartAccessor) (Object) part;
        int count = part.skipDraw ? 0 : access.caustica$cubes().size();
        for (ModelPart child : access.caustica$children().values()) {
            count += countVisibleCuboids(child);
        }
        return count;
    }

    @Override
    public OrderedSubmitNodeCollector order(int order) {
        if (order == 0) {
            return this;
        }
        if (order > 0 && order < cachedOrders.length) {
            return cachedOrders[order];
        }
        return new OrderedView(order);
    }

    static int orderOf(OrderedSubmitNodeCollector collector) {
        return collector instanceof OrderedView view ? view.order : 0;
    }

    /** Capture a list of baked quads (items / block models), each textured from its sprite's atlas. */
    private void addQuads(Matrix4f pose, List<BakedQuad> quads, int[] tintLayers) {
        int idxStart = capture.idx.size();
        long started = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            for (BakedQuad q : quads) {
                addQuad(pose, q, tintLayers);
            }
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.bakedQuads", started);
            countBakedOutput(idxStart);
        }
    }

    private void countBakedOutput(int idxStart) {
        if (!profileDynamicEntity) {
            return;
        }
        int quads = (capture.idx.size() - idxStart) / 6;
        RtFrameStats.FRAME.count("entityBakedQuads", quads);
        RtFrameStats.FRAME.count("entityBakedVertices", (long) quads * 4L);
    }

    /** Capture one baked quad, resolving its atlas (block vs item) to a bindless slot stamped per-prim. */
    private void addQuad(Matrix4f pose, BakedQuad q, int[] tintLayers) {
        TextureAtlasSprite sprite = resolveBlockAtlasSprite(q);
        capture.currentTexSlot = sprite != null
                ? RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation())
                : 0;
        // Baked item quads retain the block model's material layer. Mirror terrain's classification so
        // dropped and held translucent block items (glass, ice, etc.) use the thin-dielectric variant
        // instead of the opaque DEFAULT variant. No BlockState reaches submitItem, so the layer is the
        // authoritative semantic available here; glass-model roughness/IOR are profile-independent.
        boolean transmissive = q.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT;
        boolean stochasticAlpha = !transmissive && isTranslucent(q.materialInfo().itemRenderType());
        capture.currentAlphaBucket = alphaBucket(q.materialInfo().layer(), stochasticAlpha);
        int quadEmission = q.materialInfo().lightEmission();
        boolean emitting = activeSubmittedItemLight > 0 || quadEmission > 0
                || (activeSubmittedItemState != null && activeSubmittedItemState.getLightEmission() > 0);
        if (activeSubmittedItemState != null) {
            setBlockSpriteMaterial(sprite, activeSubmittedItemState, transmissive, stochasticAlpha, emitting);
        } else {
            setSpriteMaterial(sprite, transmissive ? RtMaterials.Profile.GLASS : RtMaterials.Profile.DEFAULT,
                    transmissive, stochasticAlpha, emitting);
        }
        capture.currentOrder = 0; // baked-quad paths never stack decal layers
        int color = ARGB.multiply(averageBakedColor(q), tintColor(q.materialInfo().tintIndex(), tintLayers));
        float emission = Math.max(activeSubmittedItemLight, quadEmission) / 15f;
        capture.addBakedQuad(pose, q, color, emission);
    }

    /** Resolve block-atlas geometry through the same immutable material snapshot as terrain. */
    private void setSpriteMaterial(TextureAtlasSprite sprite, boolean stochasticAlpha) {
        setSpriteMaterial(sprite, RtMaterials.Profile.DEFAULT, false, stochasticAlpha);
    }

    private void setSpriteMaterial(TextureAtlasSprite sprite, RtMaterials.Profile profile,
                                   boolean transmissive, boolean stochasticAlpha) {
        setSpriteMaterial(sprite, profile, transmissive, stochasticAlpha, false);
    }

    private void setSpriteMaterial(TextureAtlasSprite sprite, RtMaterials.Profile profile,
                                   boolean transmissive, boolean stochasticAlpha, boolean emitting) {
        if (sprite != null && TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
            int materialId = RtMaterialRegistry.INSTANCE.requireSnapshot()
                    .resolve(sprite, profile, transmissive, emitting);
            capture.currentMaterialId = stochasticAlpha
                    ? RtMaterialRegistry.INSTANCE.withStochasticAlpha(materialId) : materialId;
        } else if (sprite != null && RtEntityTextures.entityPbr()) {
            capture.currentMaterialId =
                    RtMaterialRegistry.INSTANCE.resolveEntitySprite(sprite, stochasticAlpha, emitting);
        } else {
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha, emitting);
        }
    }

    /** Whether a render type is alpha-blended (translucent) — its pipeline's color target has a blend
     *  function. Cutout/solid have none. Drives stochastic entity transparency in any_hit.rahit. */
    private static ColorTargetState firstColorTarget(RenderPipeline pipeline) {
        var targets = pipeline.getColorTargetStates();
        return targets.isEmpty() ? null : targets.getFirst();
    }

    @Override
    public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack poseStack,
            RenderType renderType, int lightCoords, int overlayCoords, int tintedColor,
            ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
        // Damage overlays are applied by the RT world shader, not added as coplanar entity geometry.
    }

    @Override
    public void submitTextBackground(PoseStack poseStack, float x0, float y0, float x1, float y1,
            int color, Font.DisplayMode displayMode, int lightCoords) {
        if (capture == null) {
            return;
        }
        textGlyphVisitor.pose = poseStack.last().pose();
        textGlyphVisitor.lightCoords = lightCoords;
        textGlyphVisitor.displayMode = displayMode;
        textGlyphVisitor.order = 0;
        textGlyphVisitor.acceptRenderable(Minecraft.getInstance().font.prepareBackground(x0, y0, x1, y1, color));
    }

    private static boolean isTranslucent(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        // RenderSetup is final, so the accessor cast goes through Object (the interface is mixed in at
        // runtime), mirroring RtEntityTextures#textureLocation.
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
        ColorTargetState cts = firstColorTarget(pipeline);
        return cts != null && cts.blendFunction().isPresent();
    }

    /** Classify one vanilla submission for the entity BLAS geometry split. */
    private static int alphaBucket(RenderType renderType) {
        if (renderType == null) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
        ColorTargetState cts = firstColorTarget(pipeline);
        if (cts != null && cts.blendFunction().isPresent()) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        // Vanilla's cutout pipelines carry the exact ALPHA_CUTOUT shader define. This is more robust
        // than matching pipeline names and also works for mod-provided RenderPipelines.
        if (pipeline.getShaderDefines().values().containsKey("ALPHA_CUTOUT")
                || pipeline.getShaderDefines().flags().contains("ALPHA_CUTOUT")) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        return RtAccel.ENTITY_BUCKET_OPAQUE;
    }

    private static int alphaBucket(ChunkSectionLayer layer, boolean stochasticAlpha) {
        if (stochasticAlpha || layer == ChunkSectionLayer.TRANSLUCENT) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        return layer == ChunkSectionLayer.SOLID
                ? RtAccel.ENTITY_BUCKET_OPAQUE : RtAccel.ENTITY_BUCKET_ANY_HIT;
    }

    /** Read the draw topology so custom triangle effects are never mis-grouped as RT quads. */
    private static PrimitiveTopology primitiveTopology(RenderType renderType) {
        if (renderType == null) {
            return null;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        return ((RenderSetupAccessor) setup).caustica$pipeline().getPrimitiveTopology();
    }

    private static boolean isBannerPattern(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
        return "minecraft:pipeline/banner_pattern".equals(pipeline.getLocation().toString());
    }

    /** Resolve a quad's tint colour from its tint index + the submission's tint layers (white if untinted). */
    private static int tintColor(int tintIndex, int[] tintLayers) {
        if (tintIndex < 0 || tintLayers == null || tintIndex >= tintLayers.length) {
            return -1; // white
        }
        return tintLayers[tintIndex] | 0xFF000000; // force opaque; capture uses only the rgb
    }

    private static int averageBakedColor(BakedQuad quad) {
        BakedColors bakedColors = quad.bakedColors();
        if (bakedColors == BakedColors.DEFAULT) {
            return -1;
        }
        int sr = 0, sg = 0, sb = 0;
        for (int i = 0; i < 4; i++) {
            int c = bakedColors.color(i);
            sr += (c >> 16) & 0xFF;
            sg += (c >> 8) & 0xFF;
            sb += c & 0xFF;
        }
        return 0xFF000000 | (((sr + 2) >> 2) << 16) | (((sg + 2) >> 2) << 8) | ((sb + 2) >> 2);
    }

    /** Re-mesh a contained block-model display through the vanilla model parts so model wrappers remain effective. */
    public boolean captureBlockState(BlockState blockState, Matrix4fc transform, int[] tintLayers,
                                     PoseStack poseStack, int outlineColor) {
        if (outlineColor != 0) {
            this.outlineColor = outlineColor;
        }
        if (capture == null || blockState.isAir()) {
            return false;
        }
        BlockStateModel model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(blockState);
        if (model == null) {
            return false;
        }
        int idxBefore = capture.idx.size();
        poseStack.pushPose();
        if (transform != null) {
            poseStack.mulPose(transform);
        }
        try {
            // Display models are isolated from the world and do not apply random block offsets.
            emitBlockModel(poseStack.last().pose(), model, BlockAndTintGetter.EMPTY, BlockPos.ZERO,
                    blockState, tintLayers, 42L, false);
        } finally {
            poseStack.popPose();
        }
        return capture.idx.size() > idxBefore;
    }

    /** Emit pre-resolved {@link BlockStateModelPart}s (such as fake-air item frame models) into the entity capture. */
    public void captureBlockModelParts(List<BlockStateModelPart> parts, Matrix4fc transform, int[] tintLayers,
                                       PoseStack poseStack, int outlineColor) {
        if (capture == null || parts == null || parts.isEmpty()) {
            return;
        }
        if (outlineColor != 0) {
            this.outlineColor = outlineColor;
        }
        poseStack.pushPose();
        if (transform != null) {
            poseStack.mulPose(transform);
        }
        try {
            submitMultiLayerBlockModel(poseStack, parts, false, tintLayers, 0, 0, outlineColor);
        } finally {
            poseStack.popPose();
        }
    }

    @Override
    public void submitShadow(PoseStack poseStack, float radius, List<EntityRenderState.ShadowPiece> pieces) {
    }

    @Override
    public void submitNameTag(PoseStack poseStack, Vec3 nameTagAttachment, int offset, Component name,
                              boolean seeThrough, int lightCoords, CameraRenderState camera) {
    }


    // Sign text (AbstractSignRenderer) and any other in-world text (maps, …) land here. Mirrors
    // TextFeatureRenderer.buildGroup's own flush path exactly (same Font.prepareText/prepare8xTextOutline
    // + GlyphVisitor calls) but visits glyphs straight into the capture instead of a real vertex buffer,
    // so sign text gets real ray-traced geometry instead of being dropped.
    @Override
    public void submitText(PoseStack poseStack, float x, float y, FormattedCharSequence string, boolean dropShadow,
                           Font.DisplayMode displayMode, int lightCoords, int color, int backgroundColor, int outlineColor) {
        if (capture == null) {
            return;
        }
        Matrix4f pose = poseStack.last().pose();
        Font font = Minecraft.getInstance().font;
        textGlyphVisitor.pose = pose;
        textGlyphVisitor.lightCoords = lightCoords;
        if (outlineColor == 0) {
            textGlyphVisitor.displayMode = displayMode;
            textGlyphVisitor.order = 0;
            font.prepareText(string, x, y, color, dropShadow, false, backgroundColor).visit(textGlyphVisitor);
        } else {
            // Same two-pass outline technique as vanilla: an 8-directional expanded copy first (flat,
            // NORMAL), then the real text on top with order=1 so ray tracing separates the coplanar
            // foreground glyphs from the outline along the glyph normal without Z-fighting.
            Font.PreparedText outline = font.prepare8xTextOutline(string, x, y, outlineColor);
            Font.PreparedText text = font.prepareText(string, x, y, color, false, false, 0);
            textGlyphVisitor.displayMode = Font.DisplayMode.NORMAL;
            textGlyphVisitor.order = 0;
            outline.visit(textGlyphVisitor);
            textGlyphVisitor.displayMode = Font.DisplayMode.POLYGON_OFFSET;
            textGlyphVisitor.order = 1;
            text.visit(textGlyphVisitor);
        }
    }

    /** Resolves each glyph's render type to a bindless slot and renders it into {@link #textVertexConsumer}. */
    private final class TextGlyphVisitor implements Font.GlyphVisitor {
        Matrix4f pose;
        int lightCoords;
        Font.DisplayMode displayMode;
        int order;

        @Override
        public void acceptRenderable(TextRenderable renderable) {
            RenderType renderType = renderable.renderType(displayMode);
            boolean stochasticAlpha = isTranslucent(renderType);
            capture.currentAlphaBucket = alphaBucket(renderType);
            capture.currentTexSlot = RtEntityTextures.INSTANCE.slotFor(renderType);
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
            capture.currentOrder = order;
            capture.clearUvRemap(); // glyph U/V are already atlas-space
            renderable.render(pose, textVertexConsumer, lightCoords, false);
        }
    }

    /**
     * Adapts the builder-style {@link VertexConsumer} calls glyph rendering makes ({@code
     * addVertex(pose,x,y,z).setColor(c).setUv(u,v).setLight(light)}) into {@link RtEntityCapture}'s bulk
     * {@code addVertex}. {@code setUv2} (light, via the default {@code setLight}) is always the last call
     * per vertex in {@code BakedSheetGlyph}, so committing there is safe — no vertex is ever left pending.
     */
    private final class RtTextVertexConsumer implements VertexConsumer {
        private float vx, vy, vz;
        private int vColor = -1;
        private float vu, vv;

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            vx = x;
            vy = y;
            vz = z;
            vColor = -1;
            vu = 0f;
            vv = 0f;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            vColor = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            vColor = color;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            vu = u;
            vv = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this; // overlay unused by the capture
        }

        @Override public VertexConsumer setUv3(float u, float v) { return this; }

        @Override
        public VertexConsumer setUv2(int lightU, int lightV) {
            // Inverts VertexConsumer#setLight's default packing; light itself is unused by the capture
            // (entities are fully path-traced), so any value round-trips fine.
            int light = (lightU & 0xFFFF) | (lightV << 16);
            capture.addVertex(vx, vy, vz, vColor, vu, vv, 0, light, 0f, 0f, 0f);
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this; // planar glyph quad → emitQuad's geometric fallback is exact
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }

    @Override
    public void submitFlame(PoseStack poseStack, EntityRenderState renderState, Quaternionf rotation) {
    }

    // Leashes/leads: replicate LeashFeatureRenderer's geometry — a 24-segment curve with two crossed
    // diagonal ribbons across the 0.05-wide cross-section (the crossing keeps the leash visible from
    // every view direction), checkered per segment by darkening alternate ranks. Vanilla draws it as an
    // untextured triangle strip (POSITION_COLOR_LIGHTMAP); here each strip step becomes one RT quad on
    // the white bindless slot with the leash colour as per-prim tint. Light coords are path-traced away.
    @Override
    public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) {
        if (capture == null) {
            return;
        }
        capture.clearUvRemap();
        capture.currentOrder = 0;
        capture.currentTexSlot = RtEntityTextures.INSTANCE.whiteSlot();
        capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(false);
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_OPAQUE;
        Matrix4f pose = poseStack.last().pose();
        // Same derivation as LeashFeatureRenderer.prepare: the ribbon's horizontal half-extent is the
        // curve's ground-plane perpendicular, and the attachment offset shifts the whole curve in the
        // pose's local space (translate-then-transform == transform(v + offset)).
        float dx = (float) (leashState.end.x - leashState.start.x);
        float dy = (float) (leashState.end.y - leashState.start.y);
        float dz = (float) (leashState.end.z - leashState.start.z);
        float offsetFactor = Mth.invSqrt(dx * dx + dz * dz) * LEASH_WIDTH / 2.0f;
        float dxOff = dz * offsetFactor;
        float dzOff = dx * offsetFactor;
        if (!Float.isFinite(dxOff) || !Float.isFinite(dzOff)) {
            // Perfectly vertical leash: the ground-plane perpendicular degenerates (vanilla emits NaN
            // vertices and draws nothing). Pick an arbitrary horizontal extent instead — NaN positions
            // must never reach the capture, where they'd poison the motion/hash passes.
            dxOff = LEASH_WIDTH / 2.0f;
            dzOff = 0f;
        }
        emitLeashRibbon(pose, leashState, dx, dy, dz, dxOff, dzOff, LEASH_WIDTH, false);
        emitLeashRibbon(pose, leashState, dx, dy, dz, dxOff, dzOff, 0f, true);
    }

    /** One diagonal leash ribbon: 25 vertex pairs along the curve, quadified pairwise. */
    private void emitLeashRibbon(Matrix4f pose, EntityRenderState.LeashState state,
                                 float dx, float dy, float dz, float dxOff, float dzOff,
                                 float fudge, boolean altParity) {
        float ox = (float) state.offset.x;
        float oy = (float) state.offset.y;
        float oz = (float) state.offset.z;
        float prevAx = 0f, prevAy = 0f, prevAz = 0f, prevBx = 0f, prevBy = 0f, prevBz = 0f;
        int prevColor = 0;
        for (int k = 0; k <= LEASH_STEPS; k++) {
            float progress = (float) k / LEASH_STEPS;
            float x = dx * progress;
            float y;
            if (state.slack) {
                y = dy > 0.0f ? dy * progress * progress : dy - dy * (1.0f - progress) * (1.0f - progress);
            } else {
                y = dy * progress;
            }
            float z = dz * progress;
            // Vanilla's per-pair checker: the two crossed ribbons darken opposite ranks (backwards pass).
            float m = k % 2 == (altParity ? 1 : 0) ? 0.7f : 1.0f;
            int color = 0xFF000000
                    | ((int) (0.5f * m * 255.0f) << 16)
                    | ((int) (0.4f * m * 255.0f) << 8)
                    | (int) (0.3f * m * 255.0f);
            pose.transformPosition(ox + x - dxOff, oy + y + fudge, oz + z + dzOff, meshPos);
            float ax = meshPos.x, ay = meshPos.y, az = meshPos.z;
            pose.transformPosition(ox + x + dxOff, oy + y + LEASH_WIDTH - fudge, oz + z - dzOff, meshPos);
            float bx = meshPos.x, by = meshPos.y, bz = meshPos.z;
            if (k > 0) {
                meshX[0] = prevAx; meshY[0] = prevAy; meshZ[0] = prevAz;
                meshX[1] = prevBx; meshY[1] = prevBy; meshZ[1] = prevBz;
                meshX[2] = bx; meshY[2] = by; meshZ[2] = bz;
                meshX[3] = ax; meshY[3] = ay; meshZ[3] = az;
                capture.addDirectQuad(meshX, meshY, meshZ, ZERO_UV, ZERO_UV, 0f, 0f, 0f, prevColor);
            }
            prevAx = ax; prevAy = ay; prevAz = az;
            prevBx = bx; prevBy = by; prevBz = bz;
            prevColor = color;
        }
    }

    // Falling blocks and moving piston blocks render here. Emit through the world BlockStateModel so
    // connected textures, emissive overlays, and custom model geometry survive outside the chunk renderer.
    @Override
    public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState state, int outlineColor) {
        if (capture == null) {
            return;
        }
        if (outlineColor != 0) {
            this.outlineColor = outlineColor;
        }
        Minecraft mc = Minecraft.getInstance();
        BlockState bs = state.blockState;
        BlockStateModel model = mc.getModelManager().getBlockStateModelSet().get(bs);
        if (model == null) {
            return;
        }
        // No local catch: failures propagate through the entity-capture handler like other entities.
        emitBlockModel(poseStack.last().pose(), model, state, state.blockPos, bs,
                null, bs.getSeed(state.randomSeedPos), true);
    }

    /** Synchronously emit one block model into the active entity capture through the vanilla model parts. */
    private void emitBlockModel(Matrix4f pose, BlockStateModel model, BlockAndTintGetter view, BlockPos pos,
                                BlockState state, int[] tintLayers, long seed, boolean applyBlockOffset) {
        Vec3 offset = applyBlockOffset ? state.getOffset(pos) : Vec3.ZERO;
        emittedBlockPose = pose;
        emittedBlockView = view;
        emittedBlockState = state;
        emittedBlockPos = pos;
        emittedBlockTintLayers = tintLayers != null && tintLayers.length > 0 ? tintLayers : null;
        emittedBlockDynamicTintsLoaded = false;
        emittedBlockDynamicTints.clear();
        emittedBlockOffsetX = (float) offset.x;
        emittedBlockOffsetY = (float) offset.y;
        emittedBlockOffsetZ = (float) offset.z;
        boolean cutoutLeaves = Minecraft.getInstance().options.cutoutLeaves().get();
        int idxStart = capture.idx.size();
        long started = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            capture.clearUvRemap();
            emittedBlockRandom.setSeed(seed);
            // Extended collectParts(level, pos, ...) so position-dependent NeoForge models emit their
            // UV-remapped quads for dynamic blocks too.
            modelQuads.emit(model, view, pos, state, emittedBlockRandom, cutoutLeaves, NEVER_CULL, blockQuadSink);
        } finally {
            emittedBlockPose = null;
            emittedBlockView = null;
            emittedBlockState = null;
            emittedBlockPos = null;
            emittedBlockTintLayers = null;
            emittedBlockDynamicTintsLoaded = false;
            emittedBlockDynamicTints.clear();
            RtFrameStats.FRAME.endStage("entity.capture.submit.bakedQuads", started);
            countBakedOutput(idxStart);
        }
    }

    /** Resolve a dynamic block quad with its state-dependent profile, overrides, and emission variant. */
    private void setBlockSpriteMaterial(TextureAtlasSprite sprite, BlockState state,
                                        boolean transmissive, boolean stochasticAlpha, boolean emitting) {
        if (sprite != null && TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
            int materialId = RtMaterialRegistry.INSTANCE.requireSnapshot()
                    .resolve(sprite, state, transmissive, emitting);
            capture.currentMaterialId = stochasticAlpha
                    ? RtMaterialRegistry.INSTANCE.withStochasticAlpha(materialId) : materialId;
        } else {
            setSpriteMaterial(sprite, RtMaterials.profile(state), transmissive, stochasticAlpha, emitting);
        }
    }

    private void addEmittedBlockQuad(BakedQuad quad, ChunkSectionLayer layer) {
        addBakedModelQuad(emittedBlockPose, quad, layer, emittedBlockTintLayers, emittedBlockView, emittedBlockPos,
                emittedBlockState, emittedBlockOffsetX, emittedBlockOffsetY, emittedBlockOffsetZ);
    }

    // FallingBlockEntity renders its block model here. Capture every part's quads (direction-independent
    // + all six cullface lists), block-atlas textured (slot 0).
    @Override
    public void submitBlockModel(PoseStack poseStack, RenderType renderType, List<BlockStateModelPart> parts,
                                 int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
        if (capture == null) {
            return;
        }
        if (outlineColor != 0) {
            this.outlineColor = outlineColor;
        }
        Matrix4f pose = poseStack.last().pose();
        BlockState prevState = activeSubmittedItemState;
        int prevLight = activeSubmittedItemLight;
        BlockState contextState = entityBlockContext;
        if (contextState != null) {
            activeSubmittedItemState = contextState;
            activeSubmittedItemLight = contextState.getLightEmission();
        }
        try {
            for (BlockStateModelPart part : parts) {
                addQuads(pose, part.getQuads(null), tintLayers);
                for (Direction d : DIRECTIONS) {
                    addQuads(pose, part.getQuads(d), tintLayers);
                }
            }
        } finally {
            activeSubmittedItemState = prevState;
            activeSubmittedItemLight = prevLight;
        }
    }

    @Override
    public void submitMultiLayerBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts,
                                           boolean hasTranslucency, int[] tintLayers,
                                           int lightCoords, int overlayCoords, int outlineColor) {
        if (capture == null) {
            return;
        }
        if (outlineColor != 0) {
            this.outlineColor = outlineColor;
        }
        Matrix4f pose = poseStack.last().pose();
        BlockState prevState = activeSubmittedItemState;
        int prevLight = activeSubmittedItemLight;
        BlockState contextState = entityBlockContext;
        if (contextState != null) {
            activeSubmittedItemState = contextState;
            activeSubmittedItemLight = contextState.getLightEmission();
        }
        try {
            for (BlockStateModelPart part : parts) {
                addQuads(pose, part.getQuads(null), tintLayers);
                for (Direction d : DIRECTIONS) {
                    addQuads(pose, part.getQuads(d), tintLayers);
                }
            }
        } finally {
            activeSubmittedItemState = prevState;
            activeSubmittedItemLight = prevLight;
        }
    }

    // Held weapons/tools (via the in-hand layer) + dropped items (ItemEntity) render here as baked
    // quads on the block atlas. Capture them block-atlas textured (slot 0).
    @Override
    public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords, int overlayCoords,
                           int outlineColor, int[] tintLayers, ItemQuads quads, ItemStackRenderState.FoilType foilType) {
        if (capture == null) {
            return;
        }
        if (outlineColor != 0) {
            this.outlineColor = outlineColor;
        }
        ItemStack contextStack = capturingLivingEntity
                ? switch (displayContext) {
                    case THIRD_PERSON_RIGHT_HAND, FIRST_PERSON_RIGHT_HAND -> entityRightHandStack;
                    case THIRD_PERSON_LEFT_HAND, FIRST_PERSON_LEFT_HAND -> entityLeftHandStack;
                    case HEAD -> entityHeadStack;
                    // Fox/Panda/Villager/Witch/Dolphin mouth- and hand-held items render with
                    // HoldingEntityRenderState's GROUND context while the capture has no dedicated ground stack;
                    // fall back to the main hand.
                    case GROUND, FIXED -> (entityGroundStack == null || entityGroundStack.isEmpty())
                            ? entityMainHandStack : entityGroundStack;
                    default -> entityGroundStack;
                }
                : entityGroundStack;
        activeSubmittedItemState = RtDynamicLights.resolveEmissiveBlockState(contextStack);
        activeSubmittedItemLight = RtDynamicLights.resolveItemLightLevel(contextStack);
        try {
            addQuads(poseStack.last().pose(), quads.all(), tintLayers);
        } finally {
            activeSubmittedItemState = null;
            activeSubmittedItemLight = 0;
        }
    }

    /** Capture one baked quad (block model / item) with its effective chunk layer, state-dependent
     *  profile, overrides, baked colors, and emission variant. */
    private void addBakedModelQuad(Matrix4f pose, BakedQuad quad, ChunkSectionLayer layer, int[] tintLayers,
                                   BlockAndTintGetter view, BlockPos pos, BlockState state,
                                   float offsetX, float offsetY, float offsetZ) {
        // Sprite resolution: materialInfo().sprite() is the fast path, while connected-texture models emit
        // UV-remapped quads whose declared sprite is the base tile and whose vertex UVs point into the
        // connected variant's atlas region. When the UV centroid falls outside the declared sprite's
        // rectangle, reverse-lookup the block atlas to recover the variant sprite.
        TextureAtlasSprite sprite = resolveBlockAtlasSprite(quad);
        capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(
                sprite != null ? sprite.atlasLocation() : TextureAtlas.LOCATION_BLOCKS);
        // Chunk-layer translucency denotes a block-derived dielectric; a blended item render type denotes
        // ordinary stochastic alpha when the quad did not come from such a layer.
        boolean transmissive = layer == ChunkSectionLayer.TRANSLUCENT;
        boolean stochasticAlpha = !transmissive && isTranslucent(quad.materialInfo().itemRenderType());
        capture.currentAlphaBucket = alphaBucket(layer, stochasticAlpha);
        int stateEmission = state != null
                ? (view != null && pos != null ? state.getLightEmission(view, pos) : state.getLightEmission())
                : 0;
        int quadEmission = quad.materialInfo().lightEmission();
        boolean emitting = stateEmission > 0 || quadEmission > 0;
        if (state != null) {
            setBlockSpriteMaterial(sprite, state, transmissive, stochasticAlpha, emitting);
        } else {
            setSpriteMaterial(sprite, transmissive ? RtMaterials.Profile.GLASS : RtMaterials.Profile.DEFAULT,
                    transmissive, stochasticAlpha, emitting);
        }
        capture.currentOrder = 0; // baked-quad paths never stack decal layers
        for (int i = 0; i < 4; i++) {
            Vector3fc p = quad.position(i);
            pose.transformPosition(p.x() + offsetX, p.y() + offsetY, p.z() + offsetZ, meshPos);
            meshX[i] = meshPos.x;
            meshY[i] = meshPos.y;
            meshZ[i] = meshPos.z;
            long uv = quad.packedUV(i);
            meshU[i] = Float.intBitsToFloat((int) (uv >>> 32));
            meshV[i] = Float.intBitsToFloat((int) uv);
        }
        int tintIndex = quad.materialInfo().tintIndex();
        int tint = tintColor(tintIndex, tintLayers);
        if (tintIndex >= 0 && tintLayers == null && state != null && view != null && pos != null) {
            BlockTintSource source = Minecraft.getInstance().getBlockColors()
                    .getTintSource(state, tintIndex);
            if (source != null) {
                tint = source.colorInWorld(state, view, pos) | 0xFF000000;
            } else {
                if (!emittedBlockDynamicTintsLoaded) {
                    emittedBlockDynamicTints.clear();
                    IClientBlockExtensions.of(state).collectDynamicTintValues(
                            state, view, pos, emittedBlockDynamicTints);
                    emittedBlockDynamicTintsLoaded = true;
                }
                if (tintIndex < emittedBlockDynamicTints.size()) {
                    tint = emittedBlockDynamicTints.getInt(tintIndex) | 0xFF000000;
                }
            }
        }
        int color = ARGB.multiply(averageBakedColor(quad), tint);
        float emission = Math.max(stateEmission, quadEmission) / 15f;
        capture.addDirectQuad(meshX, meshY, meshZ, meshU, meshV, 0f, 0f, 0f, color, emission);
    }

    /**
     * The quad's authored sprite, or the connected-texture variant found at its UV centroid when that
     * centroid lies outside the authored block-atlas sprite's rectangle.
     */
    private static TextureAtlasSprite resolveBlockAtlasSprite(BakedQuad quad) {
        TextureAtlasSprite sprite = quad.materialInfo().sprite();
        if (sprite == null || !TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
            return sprite;
        }
        float cu = 0f, cv = 0f;
        for (int i = 0; i < 4; i++) {
            long uv = quad.packedUV(i);
            cu += Float.intBitsToFloat((int) (uv >>> 32));
            cv += Float.intBitsToFloat((int) uv);
        }
        cu *= 0.25f;
        cv *= 0.25f;
        if (cu < sprite.getU0() || cu > sprite.getU1() || cv < sprite.getV0() || cv > sprite.getV1()) {
            AtlasSpriteFinder finder = AtlasSpriteFinder.of(Minecraft.getInstance()
                    .getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS));
            if (finder != null) {
                TextureAtlasSprite found = finder.find(cu, cv);
                if (found != null) {
                    return found;
                }
            }
        }
        return sprite;
    }

    @Override
    public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, int progress, boolean isBlockTranslucent) {
    }

    @Override
    public void submitShapeOutline(PoseStack poseStack, VoxelShape shape, RenderType renderType, int color,
                                   float width, boolean afterTerrain) {
    }

    @Override
    public void submitCustomGeometry(PoseStack poseStack, RenderType renderType,
                                     SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
        submitCustomGeometryWithOrder(0, poseStack, renderType, customGeometryRenderer);
    }

    private void submitCustomGeometryWithOrder(int order, PoseStack poseStack, RenderType renderType,
                                               SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
        if (capture == null) {
            return;
        }
        PrimitiveTopology topology = primitiveTopology(renderType);
        boolean lines = topology == PrimitiveTopology.LINES || topology == PrimitiveTopology.DEBUG_LINES
                || renderType == RenderTypes.lines() || renderType == RenderTypes.linesTranslucent();
        if (!lines && topology != PrimitiveTopology.QUADS) {
            return;
        }

        capture.currentOrder = order;
        capture.clearUvRemap(); // custom callbacks already emit final texture/atlas UV coordinates
        boolean stochasticAlpha = isTranslucent(renderType);
        // Lines are untextured: bind the white slot so albedo is exactly the vertex colour (slot 0 is
        // the block atlas, whose (0,0) texel would tint the ribbon arbitrarily).
        capture.currentTexSlot = lines ? RtEntityTextures.INSTANCE.whiteSlot()
                : RtEntityTextures.INSTANCE.slotFor(renderType);
        capture.currentMaterialId = lines
                ? RtMaterialRegistry.INSTANCE.entityFallbackId(false)
                : RtEntityTextures.INSTANCE.materialIdFor(renderType, stochasticAlpha);
        capture.currentAlphaBucket = lines ? RtAccel.ENTITY_BUCKET_OPAQUE : alphaBucket(renderType);

        if (lines) {
            lineVertexConsumer.begin();
            customGeometryRenderer.render(poseStack.last(), lineVertexConsumer);
            lineVertexConsumer.finish();
        } else {
            customQuadVertexConsumer.begin();
            customGeometryRenderer.render(poseStack.last(), customQuadVertexConsumer);
            customQuadVertexConsumer.finish();
            capture.requireCompleteQuads("custom geometry " + renderType);
        }
    }

    /**
     * Converts builder-style custom quad vertices into the bulk vertex form consumed by
     * {@link RtEntityCapture}. A new vertex commits the previous one because vanilla does not expose an
     * explicit endVertex call; {@link #finish()} commits the final vertex after the callback returns.
     */
    private final class RtCustomQuadVertexConsumer implements VertexConsumer {
        private float x, y, z, u, v, nx, ny, nz;
        private int color;
        private boolean pending;

        void begin() {
            pending = false;
        }

        void finish() {
            commit();
        }

        private void commit() {
            if (!pending) {
                return;
            }
            capture.addVertex(x, y, z, color, u, v, 0, 0, nx, ny, nz);
            pending = false;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            commit();
            this.x = x;
            this.y = y;
            this.z = z;
            this.u = 0f;
            this.v = 0f;
            this.nx = 0f;
            this.ny = 0f;
            this.nz = 0f;
            this.color = -1;
            this.pending = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            color = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            this.color = color;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            this.u = u;
            this.v = v;
            return this;
        }

        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            this.nx = x;
            this.ny = y;
            this.nz = z;
            return this;
        }

        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }

    /** Expands each raster line segment into two crossed, camera-independent RT ribbons. */
    private final class RtLineVertexConsumer implements VertexConsumer {
        private static final float WORLD_UNITS_PER_PIXEL = 0.0025f;
        private final float[] ax = new float[4], ay = new float[4], az = new float[4];
        private float x, y, z, width;
        private int color;
        private boolean pending;
        private boolean haveFirst;
        private float firstX, firstY, firstZ, firstWidth;
        private int firstColor;

        void begin() {
            pending = false;
            haveFirst = false;
        }

        void finish() {
            commit();
            if (haveFirst) {
                haveFirst = false;
                throw new IllegalStateException("custom line geometry left an unmatched vertex");
            }
        }

        private void commit() {
            if (!pending) {
                return;
            }
            if (!haveFirst) {
                firstX = x;
                firstY = y;
                firstZ = z;
                firstWidth = width;
                firstColor = color;
                haveFirst = true;
            } else {
                emitSegment(firstX, firstY, firstZ, x, y, z,
                        Math.max(firstWidth, width), firstColor);
                haveFirst = false;
            }
            pending = false;
        }

        private void emitSegment(float x0, float y0, float z0, float x1, float y1, float z1,
                                 float pixelWidth, int color) {
            float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
            float length = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length <= 1.0e-6f) {
                return;
            }
            dx /= length;
            dy /= length;
            dz /= length;
            float halfWidth = Math.max(0.0015f, pixelWidth * WORLD_UNITS_PER_PIXEL * 0.5f);

            // Cross the segment with the least-parallel cardinal axis for a stable perpendicular.
            float px, py, pz;
            float adx = Math.abs(dx), ady = Math.abs(dy), adz = Math.abs(dz);
            if (adx <= ady && adx <= adz) {
                px = 0f;
                py = dz;
                pz = -dy;
            } else if (ady <= adz) {
                px = -dz;
                py = 0f;
                pz = dx;
            } else {
                px = dy;
                py = -dx;
                pz = 0f;
            }
            float plen = (float) Math.sqrt(px * px + py * py + pz * pz);
            px = px / plen * halfWidth;
            py = py / plen * halfWidth;
            pz = pz / plen * halfWidth;
            emitRibbon(x0, y0, z0, x1, y1, z1, px, py, pz, color);

            float qx = (dy * pz - dz * py);
            float qy = (dz * px - dx * pz);
            float qz = (dx * py - dy * px);
            emitRibbon(x0, y0, z0, x1, y1, z1, qx, qy, qz, color);
        }

        private void emitRibbon(float x0, float y0, float z0, float x1, float y1, float z1,
                                float px, float py, float pz, int color) {
            ax[0] = x0 - px; ay[0] = y0 - py; az[0] = z0 - pz;
            ax[1] = x1 - px; ay[1] = y1 - py; az[1] = z1 - pz;
            ax[2] = x1 + px; ay[2] = y1 + py; az[2] = z1 + pz;
            ax[3] = x0 + px; ay[3] = y0 + py; az[3] = z0 + pz;
            capture.addDirectQuad(ax, ay, az, ZERO_UV, ZERO_UV, 0f, 0f, 0f, color);
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            commit();
            this.x = x;
            this.y = y;
            this.z = z;
            this.width = 1f;
            this.color = -1;
            this.pending = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            color = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override public VertexConsumer setColor(int color) { this.color = color; return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { this.width = width; return this; }
    }

    /**
     * Stateless ordered view returned by {@link #order(int)}. Binding the decal-stacking rank to the
     * view ensures skipped submissions never leak an order into subsequent direct calls and multiple
     * submissions issued on the same view all keep that rank.
     */
    private final class OrderedView implements OrderedSubmitNodeCollector {
        private final int order;

        private OrderedView(int order) {
            this.order = order;
        }

        @Override
        public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                    int lightCoords, int overlayCoords, int tintedColor, UvMapping uvMapping,
                                    int outlineColor) {
            submitModelWithOrder(order, model, state, poseStack, renderType, lightCoords, overlayCoords,
                    tintedColor, uvMapping, outlineColor);
        }

        @Override
        public void submitCustomGeometry(PoseStack poseStack, RenderType renderType,
                                         SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
            submitCustomGeometryWithOrder(order, poseStack, renderType, customGeometryRenderer);
        }

        @Override
        public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack poseStack,
                                               RenderType renderType, int lightCoords, int overlayCoords,
                                               int tintedColor,
                                               ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
            RtEntityCollector.this.submitCrumblingOverlay(model, state, poseStack, renderType, lightCoords,
                    overlayCoords, tintedColor, crumblingOverlay);
        }

        @Override
        public void submitTextBackground(PoseStack poseStack, float x0, float y0, float x1, float y1,
                                         int color, Font.DisplayMode displayMode, int lightCoords) {
            RtEntityCollector.this.submitTextBackground(poseStack, x0, y0, x1, y1, color, displayMode, lightCoords);
        }

        @Override
        public void submitShadow(PoseStack poseStack, float radius, List<EntityRenderState.ShadowPiece> pieces) {
            RtEntityCollector.this.submitShadow(poseStack, radius, pieces);
        }

        @Override
        public void submitNameTag(PoseStack poseStack, Vec3 nameTagAttachment, int offset, Component name,
                                  boolean seeThrough, int lightCoords, CameraRenderState camera) {
            RtEntityCollector.this.submitNameTag(poseStack, nameTagAttachment, offset, name, seeThrough,
                    lightCoords, camera);
        }

        @Override
        public void submitText(PoseStack poseStack, float x, float y, FormattedCharSequence string,
                               boolean dropShadow, Font.DisplayMode displayMode, int lightCoords,
                               int color, int backgroundColor, int outlineColor) {
            RtEntityCollector.this.submitText(poseStack, x, y, string, dropShadow, displayMode, lightCoords,
                    color, backgroundColor, outlineColor);
        }

        @Override
        public void submitFlame(PoseStack poseStack, EntityRenderState renderState, Quaternionf rotation) {
            RtEntityCollector.this.submitFlame(poseStack, renderState, rotation);
        }

        @Override
        public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) {
            RtEntityCollector.this.submitLeash(poseStack, leashState);
        }

        @Override
        public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState state, int outlineColor) {
            RtEntityCollector.this.submitMovingBlock(poseStack, state, outlineColor);
        }

        @Override
        public void submitBlockModel(PoseStack poseStack, RenderType renderType, List<BlockStateModelPart> parts,
                                     int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
            RtEntityCollector.this.submitBlockModel(poseStack, renderType, parts, tintLayers, lightCoords,
                    overlayCoords, outlineColor);
        }

        @Override
        public void submitMultiLayerBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts,
                                               boolean hasTranslucency, int[] tintLayers,
                                               int lightCoords, int overlayCoords, int outlineColor) {
            RtEntityCollector.this.submitMultiLayerBlockModel(poseStack, parts, hasTranslucency, tintLayers,
                    lightCoords, overlayCoords, outlineColor);
        }

        @Override
        public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords,
                               int overlayCoords, int outlineColor, int[] tintLayers, ItemQuads quads,
                               ItemStackRenderState.FoilType foilType) {
            RtEntityCollector.this.submitItem(poseStack, displayContext, lightCoords, overlayCoords,
                    outlineColor, tintLayers, quads, foilType);
        }

        @Override
        public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, int progress,
                                             boolean isBlockTranslucent) {
            RtEntityCollector.this.submitBreakingBlockModel(poseStack, parts, progress, isBlockTranslucent);
        }

        @Override
        public void submitShapeOutline(PoseStack poseStack, VoxelShape shape, RenderType renderType, int color,
                                       float width, boolean afterTerrain) {
            RtEntityCollector.this.submitShapeOutline(poseStack, shape, renderType, color, width, afterTerrain);
        }

        @Override
        public void submitQuadParticleGroup(QuadParticleRenderState particles) {
            RtEntityCollector.this.submitQuadParticleGroup(particles);
        }

        @Override
        public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group, CameraRenderState camera,
                                          boolean onTop) {
            RtEntityCollector.this.submitGizmoPrimitives(group, camera, onTop);
        }
    }

    @Override
    public void submitQuadParticleGroup(QuadParticleRenderState particles) {
    }

    @Override
    public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group, CameraRenderState camera, boolean onTop) {
    }
}
