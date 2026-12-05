package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtFrameStats;
import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.DebugLevelSource;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.neoforged.neoforge.common.world.AuxiliaryLightManager;
import net.neoforged.neoforge.model.data.ModelData;

import java.lang.ref.WeakReference;

/**
 * Persistent, render-thread-only cache of per-section palette snapshots for RT tessellation, replacing
 * vanilla's per-pass {@link net.minecraft.client.renderer.chunk.RenderRegionCache}.
 *
 * <p>The vanilla cache dedupes {@code SectionCopy}s only within one dispatch pass, so during a streaming
 * fill a section's palette was re-copied ({@code SimpleBitStorage.copy}, the top CPU hotspot while
 * flying) by up to 27 neighbouring dispatches across passes — and every {@code SectionCopy} also cloned
 * the owning chunk's <em>entire</em> block-entity map, which the RT mesher never reads (block entities
 * render through {@code RtEntities}). Entries here are palette-only and live until the section is
 * edited (dirty hook), its column unloads or leaves the window, or LRU eviction — so a section is
 * copied once per load/edit instead of once per neighbouring dispatch.
 *
 * <p>A cached {@link PalettedContainer} copy is immutable after creation; concurrent reads from worker
 * threads (including one copy shared by several in-flight regions) are safe, matching how vanilla's
 * {@code SectionCopy} containers were already shared within a pass. Cache mutation stays on the render
 * thread.
 */
final class RtSectionSnapshots {
    // Bounds worst-case cache memory to ~16 MB (palette copies run ~2-4 KB). Dispatch is column-coherent
    // nearest-first, so the live working set (in-flight neighbourhoods) is far smaller than this.
    private static final int MAX_ENTRIES = 4096;
    /** Cache/region marker for a section with no copyable states (all air, unloaded, or out of range). */
    private static final Object AIR = new Object();

    private record CachedSection(WeakReference<LevelChunk> chunkRef, Object states) {
    }

    private final Long2ObjectLinkedOpenHashMap<CachedSection> cache = new Long2ObjectLinkedOpenHashMap<>();

    /** Snapshot the 3×3×3 neighbourhood of a section, reusing cached palette copies (render thread). */
    Region createRegion(ClientLevel level, int scx, int scy, int scz) {
        Object[] sections = new Object[27];
        AuxiliaryLightManager[] auxLightManagers = new AuxiliaryLightManager[9];
        for (int z = -1; z <= 1; z++) {
            int cz = scz + z;
            for (int x = -1; x <= 1; x++) {
                int cx = scx + x;
                LevelChunk chunk = level.getChunk(cx, cz);
                auxLightManagers[(z + 1) * 3 + (x + 1)] = chunk.getAuxLightManager(new ChunkPos(cx, cz));
                for (int y = -1; y <= 1; y++) {
                    sections[(x + 1) + (y + 1) * 3 + (z + 1) * 9] = section(chunk, cx, scy + y, cz);
                }
            }
        }
        Long2ObjectFunction<ModelData> modelDataSnapshot = level.getModelDataManager()
                .snapshotSectionRegion(scx - 1, scy - 1, scz - 1, scx + 1, scy + 1, scz + 1);
        return new Region(level, scx - 1, scy - 1, scz - 1, sections, modelDataSnapshot, auxLightManagers);
    }

    /** Drop a stale entry (edited section, or its column unloaded / left the window). Render thread. */
    void invalidate(long sectionKey) {
        cache.remove(sectionKey);
    }

    void clear() {
        cache.clear();
    }

    private Object section(LevelChunk chunk, int scx, int scy, int scz) {
        long key = RtTerrain.sectionKey(scx, scy, scz);
        if (chunk instanceof EmptyLevelChunk) {
            cache.remove(key);
            return AIR;
        }
        LevelChunkSection[] chunkSections = chunk.getSections();
        int index = chunk.getSectionIndexFromSectionY(scy);
        if (index < 0 || index >= chunkSections.length) {
            return AIR;
        }
        CachedSection cached = cache.getAndMoveToLast(key);
        if (cached != null && cached.chunkRef.get() == chunk) {
            return cached.states;
        }
        LevelChunkSection section = chunkSections[index];
        Object copy;
        if (section.hasOnlyAir()) {
            copy = AIR;
        } else {
            RtFrameStats.FRAME.count("sectionCopies", 1);
            copy = section.getStates().copy();
        }
        cache.putAndMoveToLast(key, new CachedSection(new WeakReference<>(chunk), copy));
        if (cache.size() > MAX_ENTRIES) {
            cache.removeFirst();
        }
        return copy;
    }

    /**
     * The immutable 3×3×3 view a tessellation job reads. Mirrors vanilla's
     * {@code RenderSectionRegion} except that {@link #getBlockEntity} always returns null: the RT
     * mesher never queries block entities (they render through {@code RtEntities}), which is what lets
     * the snapshot skip {@code SectionCopy}'s per-copy clone of the whole chunk's block-entity map.
     */
    static final class Region implements BlockAndTintGetter {
        private final ClientLevel level;
        private final int minSectionX;
        private final int minSectionY;
        private final int minSectionZ;
        private final Object[] sections; // PalettedContainer<BlockState> or AIR, x-then-y-then-z minor
        private final Long2ObjectFunction<ModelData> modelDataSnapshot;
        private final AuxiliaryLightManager[] auxLightManagers;
        private final CardinalLighting cardinalLighting;
        private final LevelLightEngine lightEngine;
        private final boolean debug;

        Region(ClientLevel level, int minSectionX, int minSectionY, int minSectionZ, Object[] sections,
               Long2ObjectFunction<ModelData> modelDataSnapshot, AuxiliaryLightManager[] auxLightManagers) {
            this.level = level;
            this.minSectionX = minSectionX;
            this.minSectionY = minSectionY;
            this.minSectionZ = minSectionZ;
            this.sections = sections;
            this.modelDataSnapshot = modelDataSnapshot;
            this.auxLightManagers = auxLightManagers;
            this.cardinalLighting = level.cardinalLighting();
            this.lightEngine = level.getLightEngine();
            this.debug = level.isDebug();
        }

        @Override
        @SuppressWarnings("unchecked")
        public BlockState getBlockState(BlockPos pos) {
            int x = pos.getX();
            int y = pos.getY();
            int z = pos.getZ();
            if (debug) {
                BlockState state = null;
                if (y == 60) {
                    state = Blocks.BARRIER.defaultBlockState();
                }
                if (y == 70) {
                    state = DebugLevelSource.getBlockStateFor(x, z);
                }
                return state == null ? Blocks.AIR.defaultBlockState() : state;
            }
            int index = sectionIndex(
                    SectionPos.blockToSectionCoord(x) - minSectionX,
                    SectionPos.blockToSectionCoord(y) - minSectionY,
                    SectionPos.blockToSectionCoord(z) - minSectionZ);
            if (index < 0) {
                return Blocks.AIR.defaultBlockState();
            }
            Object section = sections[index];
            if (section == AIR) {
                return Blocks.AIR.defaultBlockState();
            }
            return ((PalettedContainer<BlockState>) section).get(x & 15, y & 15, z & 15);
        }

        static int sectionIndex(int dx, int dy, int dz) {
            if ((dx | dy | dz) < 0 || dx >= 3 || dy >= 3 || dz >= 3) {
                return -1;
            }
            return dx + dy * 3 + dz * 9;
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public CardinalLighting cardinalLighting() {
            return cardinalLighting;
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return lightEngine;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null; // never queried by the RT mesher — see class javadoc
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            return level.getBlockTint(pos, resolver);
        }

        @Override
        public int getMinY() {
            return level.getMinY();
        }

        @Override
        public int getHeight() {
            return level.getHeight();
        }

        @Override
        public ModelData getModelData(BlockPos pos) {
            return modelDataSnapshot.get(pos.asLong());
        }

        @Override
        public AuxiliaryLightManager getAuxLightManager(ChunkPos pos) {
            int dx = pos.x() - minSectionX;
            int dz = pos.z() - minSectionZ;
            if ((dx | dz) < 0 || dx >= 3 || dz >= 3) {
                return null;
            }
            return auxLightManagers[dz * 3 + dx];
        }
    }
}
