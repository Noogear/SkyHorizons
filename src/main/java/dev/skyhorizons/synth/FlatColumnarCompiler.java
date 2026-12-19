package dev.skyhorizons.synth;

import dev.skyhorizons.codec.CanonicalBlockStates;
import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.codec.WireCompressor;
import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.MacroDensitySampler;
import dev.skyhorizons.nms.NmsBridge;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zero-{@code ProtoChunk} L1-cache flat columnar chunk compiler.
 *
 * <p>Hot-path design principles:
 * <ul>
 *   <li>Fixed compile-time byte IDs ({@code 0..11}) for all core terrain/surface materials:
 *       zero per-column {@code internState} or {@code canonicalize} calls.</li>
 *   <li>Unified {@link BiomeFastSpec} cache: 1 lookup per biome resolves surface profile,
 *       snow/ice flags, baked feature stamps, biome registry ID, and pre-encoded single-biome wire bytes.</li>
 *   <li>Separate register-resident uniform-biome vs multi-biome surface & stamp paths.</li>
 *   <li>Single-pass fused buried 6-neighbor occlusion + histogram counting per active section.</li>
 *   <li>Thread-local reusable {@link RegistryFriendlyByteBuf} avoiding per-chunk Netty pool & wrapper allocation.</li>
 * </ul></p>
 */
final class FlatColumnarCompiler {
    static final int MAT_AIR = 0;
    static final int MAT_STONE = 1;
    static final int MAT_WATER = 2;
    static final int MAT_GRASS = 3;
    static final int MAT_SNOWY_GRASS = 4;
    static final int MAT_DIRT = 5;
    static final int MAT_SAND = 6;
    static final int MAT_SANDSTONE = 7;
    static final int MAT_GRAVEL = 8;
    static final int MAT_SNOW = 9;
    static final int MAT_ICE = 10;
    static final int MAT_MYCELIUM = 11;
    static final int FIXED_MAT_COUNT = 12;

    private static final int MAX_LOCAL_MATERIALS = 250;
    private static final int CANOPY_HEADROOM = 32;
    private static final byte[] FULL_SKY_BYTES = createFullSkyBytes();

    /** Pre-resolved immutable per-biome descriptor eliminating all hot-path multi-map lookups & switches. */
    private static final class BiomeFastSpec {
        static final BiomeFastSpec UNSUPPORTED = new BiomeFastSpec(
            false, (byte) 0, (byte) 0, (byte) 0, (byte) 0, (byte) 0, false, false,
            FeatureStampLibrary.BiomePlan.UNSUPPORTED, 0, null
        );

        final boolean supported;
        final byte topId, subId, deepId, uwTopId, uwSubId;
        final boolean placeSnow, freezeIce;
        final FeatureStampLibrary.BiomePlan stampPlan;
        final int biomeRegistryId;
        final byte[] singleBiomeWire;

        BiomeFastSpec(
            boolean supported,
            byte topId, byte subId, byte deepId, byte uwTopId, byte uwSubId,
            boolean placeSnow, boolean freezeIce,
            FeatureStampLibrary.BiomePlan stampPlan,
            int biomeRegistryId, byte[] singleBiomeWire
        ) {
            this.supported = supported;
            this.topId = topId;
            this.subId = subId;
            this.deepId = deepId;
            this.uwTopId = uwTopId;
            this.uwSubId = uwSubId;
            this.placeSnow = placeSnow;
            this.freezeIce = freezeIce;
            this.stampPlan = stampPlan;
            this.biomeRegistryId = biomeRegistryId;
            this.singleBiomeWire = singleBiomeWire;
        }
    }

    static final class CompilerScratch {
        byte[] mat = new byte[128 << 8];
        final BlockState[] states = new BlockState[256];
        final int[] globalIds = new int[256];
        final boolean[] isFluid = new boolean[256];
        final boolean[] isOccluding = new boolean[256];
        final boolean[] isBuriedOccludable = new boolean[256];
        final boolean[] isReplaceable = new boolean[256];
        final byte[] lightEmission = new byte[256];
        boolean coreSeeded;
        int matCount;
        boolean anyEmitter;
        boolean matOverflow;

        final int[] surfaceY = new int[256];
        final int[] solidTopY = new int[256];
        final int[] occludeTopY = new int[256];
        final BiomeFastSpec[] colSpecs = new BiomeFastSpec[16];
        final BiomeFastSpec[] uniqueSpecs = new BiomeFastSpec[16];
        final FeatureStampLibrary.BiomePlan[] colPlans = new FeatureStampLibrary.BiomePlan[16];
        final FeatureStampLibrary.BiomePlan[] uniquePlans = new FeatureStampLibrary.BiomePlan[16];
        final int[] biomeIds16 = new int[16];
        final int[] uniqueBiomeIds = new int[16];

        final int[] counts = new int[256];
        final int[] order = new int[256];
        final int[] remap = new int[256];
        final boolean[] secHasWater = new boolean[64];

        final BitSet skyMask = new BitSet();
        final BitSet blockMask = new BitSet();
        final BitSet darkSky = new BitSet();
        final BitSet darkBlock = new BitSet();
        final ArrayList<byte[]> skyLayers = new ArrayList<>(32);
        final ArrayList<byte[]> blockLayers = new ArrayList<>(32);
        DataLayer[] blockLayerRefs = new DataLayer[64];

        final ByteBuf sectionBuf = Unpooled.buffer(16384);
        final ByteBuf biomeBuf = Unpooled.buffer(128);
        RegistryFriendlyByteBuf packetBuf;

        void ensureMatCapacity(int height) {
            int needed = height << 8;
            if (mat.length < needed) mat = new byte[needed];
        }

        void resetDynamic(FlatColumnarCompiler owner) {
            if (!coreSeeded) {
                System.arraycopy(owner.coreStates, 0, states, 0, FIXED_MAT_COUNT);
                System.arraycopy(owner.coreGlobalIds, 0, globalIds, 0, FIXED_MAT_COUNT);
                System.arraycopy(owner.coreIsFluid, 0, isFluid, 0, FIXED_MAT_COUNT);
                System.arraycopy(owner.coreIsOccluding, 0, isOccluding, 0, FIXED_MAT_COUNT);
                System.arraycopy(owner.coreIsBuriedOccludable, 0, isBuriedOccludable, 0, FIXED_MAT_COUNT);
                System.arraycopy(owner.coreIsReplaceable, 0, isReplaceable, 0, FIXED_MAT_COUNT);
                System.arraycopy(owner.coreLightEmission, 0, lightEmission, 0, FIXED_MAT_COUNT);
                coreSeeded = true;
            }
            matCount = FIXED_MAT_COUNT;
            anyEmitter = owner.coreAnyEmitter;
            matOverflow = false;
        }

        RegistryFriendlyByteBuf borrowPacketBuf(ChunkFrameEncoder encoder) {
            RegistryFriendlyByteBuf buf = packetBuf;
            if (buf == null || buf.refCnt() == 0) {
                buf = new RegistryFriendlyByteBuf(
                    WireCompressor.allocateEncodeBuffer(32768, 2_000_000, encoder.threshold(), encoder.syntheticCompressionLevel()),
                    encoder.registryAccess()
                );
                packetBuf = buf;
            } else {
                buf.clear();
            }
            return buf;
        }

        void close() {
            if (packetBuf != null && packetBuf.refCnt() > 0) {
                packetBuf.release();
                packetBuf = null;
            }
            if (sectionBuf.refCnt() > 0) sectionBuf.release();
            if (biomeBuf.refCnt() > 0) biomeBuf.release();
        }

        /** Fast interning for already-canonicalized {@link FeatureStampLibrary} stamp palette entries. */
        int internCanonical(BlockState canon) {
            int n = matCount;
            for (int i = FIXED_MAT_COUNT; i < n; i++) {
                if (states[i] == canon) return i;
            }
            for (int i = 0; i < FIXED_MAT_COUNT; i++) {
                if (states[i] == canon) return i;
            }
            return appendMaterial(canon);
        }

        int internRaw(BlockState raw) {
            return internCanonical(CanonicalBlockStates.canonicalize(raw));
        }

        private int appendMaterial(BlockState canon) {
            int n = matCount;
            if (n >= MAX_LOCAL_MATERIALS) {
                matOverflow = true;
                return MAT_STONE;
            }
            states[n] = canon;
            globalIds[n] = Block.BLOCK_STATE_REGISTRY.getId(canon);
            isFluid[n] = !canon.getFluidState().isEmpty();
            boolean occ = !canon.isAir() && canon.canOcclude();
            isOccluding[n] = occ;
            int emit = canon.getLightEmission();
            lightEmission[n] = (byte) emit;
            if (emit > 0) anyEmitter = true;
            isBuriedOccludable[n] = occ && emit == 0 && !NmsBridge.INSTANCE.isConditionallyFullOpaque(canon);
            isReplaceable[n] = canon.getBlock() == Blocks.SNOW || (canon.getBlock() instanceof LeavesBlock);
            matCount = n + 1;
            return n;
        }
    }

    private static final ScratchPool<CompilerScratch> SCRATCH = ScratchPool.of(CompilerScratch::new, CompilerScratch::close);

    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final Registry<Biome> biomeRegistry;
    private final SynthTemplates templates;
    private final ChunkBorderIndex borderIndex;
    private final FeatureStampLibrary stampLibrary;
    private final ConcurrentHashMap<Biome, BiomeFastSpec> biomeSpecCache = new ConcurrentHashMap<>(32);

    // Pre-resolved world-constant core material metadata (0..11) copied once per worker thread
    final BlockState[] coreStates = new BlockState[FIXED_MAT_COUNT];
    final int[] coreGlobalIds = new int[FIXED_MAT_COUNT];
    final boolean[] coreIsFluid = new boolean[FIXED_MAT_COUNT];
    final boolean[] coreIsOccluding = new boolean[FIXED_MAT_COUNT];
    final boolean[] coreIsBuriedOccludable = new boolean[FIXED_MAT_COUNT];
    final boolean[] coreIsReplaceable = new boolean[FIXED_MAT_COUNT];
    final byte[] coreLightEmission = new byte[FIXED_MAT_COUNT];
    final boolean coreAnyEmitter;

    private final int minY, worldHeight, worldTopY, minSectionY, sectionCount, seaLevel, heightBits;
    private final byte[] solidStoneBytes;
    private final byte[] airSectionBytes;

    FlatColumnarCompiler(
        ServerLevel level,
        ChunkFrameEncoder encoder,
        Registry<Biome> biomeRegistry,
        WorldTopology topology,
        SynthTemplates templates,
        ChunkBorderIndex borderIndex,
        MacroFeatureDecorator decorator
    ) {
        this.level = level;
        this.encoder = encoder;
        this.biomeRegistry = biomeRegistry;
        this.templates = templates;
        this.borderIndex = borderIndex;
        this.stampLibrary = decorator != null
            ? new FeatureStampLibrary(level, decorator, topology.fallbackBiome())
            : null;
        this.minY = topology.minY();
        this.worldHeight = topology.worldHeight();
        this.worldTopY = minY + worldHeight;
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.seaLevel = topology.seaLevel();
        this.heightBits = Mth.ceillog2(worldHeight + 1);
        this.solidStoneBytes = templates.solidStoneBytes;
        this.airSectionBytes = encoder.airSectionBytes();

        coreStates[MAT_AIR] = Blocks.AIR.defaultBlockState();
        coreStates[MAT_STONE] = topology.defaultBlock();
        coreStates[MAT_WATER] = topology.defaultFluid();
        coreStates[MAT_GRASS] = Blocks.GRASS_BLOCK.defaultBlockState();
        coreStates[MAT_SNOWY_GRASS] = Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, true);
        coreStates[MAT_DIRT] = Blocks.DIRT.defaultBlockState();
        coreStates[MAT_SAND] = Blocks.SAND.defaultBlockState();
        coreStates[MAT_SANDSTONE] = Blocks.SANDSTONE.defaultBlockState();
        coreStates[MAT_GRAVEL] = Blocks.GRAVEL.defaultBlockState();
        coreStates[MAT_SNOW] = Blocks.SNOW.defaultBlockState();
        coreStates[MAT_ICE] = Blocks.ICE.defaultBlockState();
        coreStates[MAT_MYCELIUM] = Blocks.MYCELIUM.defaultBlockState();

        boolean emitter = false;
        for (int i = 0; i < FIXED_MAT_COUNT; i++) {
            BlockState st = coreStates[i];
            coreGlobalIds[i] = Block.BLOCK_STATE_REGISTRY.getId(st);
            coreIsFluid[i] = !st.getFluidState().isEmpty();
            boolean occ = !st.isAir() && st.canOcclude();
            coreIsOccluding[i] = occ;
            int emit = st.getLightEmission();
            coreLightEmission[i] = (byte) emit;
            if (emit > 0) emitter = true;
            coreIsBuriedOccludable[i] = occ && emit == 0 && !NmsBridge.INSTANCE.isConditionallyFullOpaque(st);
            coreIsReplaceable[i] = (i == MAT_AIR || i == MAT_SNOW);
        }
        this.coreAnyEmitter = emitter;
    }

    /**
     * Zero-{@code ProtoChunk} compilation directly from a cached 4x4 {@link MacroDensitySampler.TileData}.
     * Returns {@code null} immediately (before touching any terrain buffers) if any biome requires
     * the full {@code MaterialSystem} / {@code ProtoChunk} fallback.
     */
    ChunkFrame tryCompile(int cx, int cz, MacroDensitySampler.TileData tile, SynthScratch sc) {
        if (tile.hitCeiling(MacroDensitySampler.TileData.chunkLocalIndex(cx, cz))) return null;

        int bandMinY = tile.bandMinY;
        int bandMaxY = tile.bandMaxY;
        int bandTopY = Math.min(worldTopY, ((bandMaxY + CANOPY_HEADROOM + 15) >> 4) << 4);
        int totalHeight = bandTopY - bandMinY;
        if (totalHeight <= 0 || (bandMinY & 15) != 0 || (totalHeight & 15) != 0 || sectionCount > 64) return null;

        CompilerScratch cs = SCRATCH.get();
        // 1. Single-pass BiomeFastSpec resolution straight from TileData (1 map lookup on uniform chunks!)
        BiomeFastSpec uniformSpec = null;
        Holder<Biome> uniformHolder = null;
        int uniqueCount;
        if (tile.isUniformBiome()) {
            uniformHolder = tile.biomePalette[0];
            uniformSpec = specFor(uniformHolder);
            if (!uniformSpec.supported) return null;
            uniqueCount = 1;
        } else {
            int qBaseX = (cx & 3) << 2;
            int qBaseZ = (cz & 3) << 2;
            Holder<Biome>[] tilePal = tile.biomePalette;
            byte[] tBiomes = tile.biomes16x16;
            uniqueCount = 0;
            Holder<Biome> firstHolder = null;
            for (int qz = 0; qz < 4; qz++) {
                int row = qz << 2;
                int tRow = (qBaseZ + qz) << 4;
                for (int qx = 0; qx < 4; qx++) {
                    Holder<Biome> bh = tilePal[tBiomes[tRow | (qBaseX + qx)] & 0xFF];
                    BiomeFastSpec sp = specFor(bh);
                    if (!sp.supported) return null;
                    int qIdx = row | qx;
                    cs.colSpecs[qIdx] = sp;
                    cs.colPlans[qIdx] = sp.stampPlan;
                    cs.biomeIds16[qIdx] = sp.biomeRegistryId;
                    boolean seen = false;
                    for (int u = 0; u < uniqueCount; u++) {
                        if (cs.uniqueSpecs[u] == sp) { seen = true; break; }
                    }
                    if (!seen) {
                        if (uniqueCount == 0) firstHolder = bh;
                        cs.uniqueSpecs[uniqueCount] = sp;
                        cs.uniquePlans[uniqueCount] = sp.stampPlan;
                        cs.uniqueBiomeIds[uniqueCount] = sp.biomeRegistryId;
                        uniqueCount++;
                    }
                }
            }
            if (uniqueCount == 1) {
                uniformSpec = cs.uniqueSpecs[0];
                uniformHolder = firstHolder;
            }
        }

        // 2. Initialize thread-local byte[] mat & exact 1x1 trilinear interpolation
        cs.ensureMatCapacity(totalHeight);
        cs.resetDynamic(this);
        byte[] mat = cs.mat;
        int densityHeight = bandMaxY - bandMinY;
        if (totalHeight > densityHeight) {
            Arrays.fill(mat, densityHeight << 8, totalHeight << 8, (byte) 0);
        }
        int[] surfaceY = cs.surfaceY;
        int[] solidTopY = cs.solidTopY;
        Arrays.fill(surfaceY, bandMinY);
        Arrays.fill(solidTopY, bandMinY - 1);

        interpolateChunk(cx, cz, tile, mat, surfaceY, solidTopY, bandMinY, bandMaxY, seaLevel);

        // 3. Branch-minimal surface coloring + bare-terrain min/max tracking in ONE 256-column pass
        int baseX = cx << 4, baseZ = cz << 4;
        long surfBounds = uniformSpec != null
            ? applyUniformSurface(mat, surfaceY, solidTopY, baseX, baseZ, bandMinY, bandTopY, seaLevel, uniformSpec)
            : applyMultiBiomeSurface(mat, surfaceY, solidTopY, baseX, baseZ, bandMinY, bandTopY, seaLevel, cs.colSpecs);
        int bareMinSurfaceY = (short) surfBounds;
        int maxSurfaceY = (short) (surfBounds >>> 16);
        int minSolidTopY = (short) (surfBounds >>> 32);
        int bareMaxSurfaceY = maxSurfaceY;

        // 4. Direct pre-baked feature stamp blitting (zero interface calls, zero canonicalize)
        if (stampLibrary != null) {
            if (uniformSpec != null) {
                if (uniformSpec.stampPlan.features.length > 0) {
                    maxSurfaceY = stampLibrary.stampUniform(
                        cx, cz, uniformSpec.stampPlan, cs, mat,
                        surfaceY, solidTopY, maxSurfaceY, bandMinY, bandTopY, borderIndex
                    );
                }
            } else {
                maxSurfaceY = stampLibrary.stampMultiBiome(
                    cx, cz, cs.colPlans, cs.uniquePlans, uniqueCount, cs, mat,
                    surfaceY, solidTopY, maxSurfaceY, bandMinY, bandTopY, borderIndex
                );
            }
        }

        // 5. Stitch cross-chunk foliage spillover (zero syscall when spillover map is empty)
        List<ChunkBorderIndex.SpillBlock> spills = borderIndex.takeSpillover(cx, cz);
        if (spills != null) {
            for (int i = 0, n = spills.size(); i < n; i++) {
                ChunkBorderIndex.SpillBlock sb = spills.get(i);
                int wy = sb.y();
                if (wy < bandMinY || wy >= bandTopY) continue;
                int col = (sb.z() << 4) | sb.x();
                int idx = ((wy - bandMinY) << 8) | col;
                if (mat[idx] == 0) {
                    mat[idx] = (byte) cs.internRaw(sb.state());
                    int ny = wy + 1;
                    if (ny > surfaceY[col]) {
                        surfaceY[col] = ny;
                        if (ny > maxSurfaceY) maxSurfaceY = ny;
                    }
                }
            }
        }
        if (cs.matOverflow) return null;

        // 6. Solid-floor seal (preserving underwater seabeds) & 6-neighbor buried occlusion bounds
        int bandStartSec = (bandMinY >> 4) - minSectionY;
        int bandEndSec = Math.min(sectionCount, (bandTopY >> 4) - minSectionY);
        int collapseBelowSec = Math.max(0, bandStartSec);
        if (minSolidTopY > minY + 17) {
            int candidate = Math.min(bandEndSec - 1, ((minSolidTopY - 1) >> 4) - minSectionY);
            for (int s = candidate; s >= bandStartSec; s--) {
                int secOff = (((minSectionY + s) << 4) - bandMinY) << 8;
                if (sectionHasNoAirOrFluid(mat, secOff)) {
                    collapseBelowSec = s;
                    break;
                }
            }
        }

        int[] occludeTopY = cs.occludeTopY;
        int maxOccludeY = Integer.MIN_VALUE;
        for (int z = 1; z < 15; z++) {
            int row = z << 4;
            for (int x = 1; x < 15; x++) {
                int col = row | x;
                int minNb = solidTopY[col];
                int n = solidTopY[col - 16]; if (n < minNb) minNb = n;
                int s = solidTopY[col + 16]; if (s < minNb) minNb = s;
                int w = solidTopY[col - 1];  if (w < minNb) minNb = w;
                int e = solidTopY[col + 1];  if (e < minNb) minNb = e;
                int top = minNb - 1;
                occludeTopY[col] = top;
                if (top > maxOccludeY) maxOccludeY = top;
            }
        }

        // 7. Resolve biome wire bytes once (zero work on uniform chunks: pre-encoded byte[]!)
        byte[] singleBiomeWire = uniformSpec != null ? uniformSpec.singleBiomeWire : null;
        ByteBuf projectedBiomeBuf = null;
        if (singleBiomeWire == null) {
            projectedBiomeBuf = cs.biomeBuf;
            projectedBiomeBuf.clear();
            if (uniqueCount <= 8) {
                writeProjectedBiomes(projectedBiomeBuf, cs.biomeIds16, cs.uniqueBiomeIds, uniqueCount);
            } else {
                int qBaseX = (cx & 3) << 2, qBaseZ = (cz & 3) << 2;
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        sc.biomes4x4[(qz << 2) | qx] = tile.biomeAt(qBaseX + qx, qBaseZ + qz);
                    }
                }
                templates.buildProjectedBiomeContainer(sc.biomes4x4).write(new FriendlyByteBuf(projectedBiomeBuf));
            }
        }

        // 8. Fused single-pass buried occlusion + histogram count + direct wire section serialization
        ByteBuf secBuf = cs.sectionBuf;
        secBuf.clear();
        Arrays.fill(cs.secHasWater, 0, sectionCount, false);
        int matCount = cs.matCount;
        int[] counts = cs.counts;
        int[] order = cs.order;
        int[] remap = cs.remap;
        boolean[] buriable = cs.isBuriedOccludable;

        for (int si = 0; si < sectionCount; si++) {
            int secBottomY = (minSectionY + si) << 4;
            if (si < collapseBelowSec) {
                secBuf.writeBytes(solidStoneBytes);
                continue;
            }
            if (secBottomY >= maxSurfaceY || secBottomY >= bandTopY || secBottomY < bandMinY) {
                secBuf.writeBytes(airSectionBytes);
                continue;
            }
            int secOff = (secBottomY - bandMinY) << 8;
            Arrays.fill(counts, 0, matCount, 0);
            if (secBottomY < maxOccludeY) {
                occludeAndCountSection(mat, secOff, secBottomY, occludeTopY, maxOccludeY, buriable, counts);
            } else {
                for (int i = 0; i < 4096; i++) {
                    counts[mat[secOff + i] & 0xFF]++;
                }
            }
            if (counts[MAT_WATER] > 0) cs.secHasWater[si] = true;
            if (counts[MAT_AIR] == 4096) {
                secBuf.writeBytes(airSectionBytes);
                continue;
            }
            writeSectionBlocks(secBuf, mat, secOff, cs.globalIds, cs.isFluid, matCount, counts, order, remap);
            if (singleBiomeWire != null) {
                secBuf.writeBytes(singleBiomeWire);
            } else {
                secBuf.writeBytes(projectedBiomeBuf, projectedBiomeBuf.readerIndex(), projectedBiomeBuf.readableBytes());
            }
        }

        // 9. Assemble final wire packet into thread-local reusable RegistryFriendlyByteBuf (zero alloc!)
        RegistryFriendlyByteBuf buf = cs.borrowPacketBuf(encoder);
        buf.writeVarInt(encoder.packetId());
        int idLen = buf.writerIndex();
        buf.writeInt(cx).writeInt(cz);
        buf.writeVarInt(1);
        Heightmap.Types.STREAM_CODEC.encode(buf, Heightmap.Types.WORLD_SURFACE);
        ByteBufCodecs.LONG_ARRAY.encode(buf, sc.packHeightmapPooled(surfaceY, minY, worldHeight, heightBits));
        buf.writeVarInt(secBuf.readableBytes());
        buf.writeBytes(secBuf);
        buf.writeVarInt(0);

        cs.skyMask.clear();
        cs.blockMask.clear();
        cs.darkSky.clear();
        cs.darkBlock.clear();
        cs.skyLayers.clear();
        cs.blockLayers.clear();

        buildCulledSkyLight(cs, sc, mat, bandMinY, bandTopY, surfaceY, bareMinSurfaceY, maxSurfaceY, collapseBelowSec);
        boolean hasNeighborLight = borderIndex.probeLightNeighborsFast(level, cx, cz, sc);
        DataLayer[] blockLayersArr = (cs.anyEmitter || hasNeighborLight)
            ? buildBlockLight(cs, sc, mat, bandMinY, bandTopY, collapseBelowSec)
            : null;
        NmsBridge.INSTANCE.writeLight(
            buf, cs.skyMask, cs.blockMask, cs.darkSky, cs.darkBlock, cs.skyLayers, cs.blockLayers
        );

        borderIndex.publishChunk(
            cx, cz, blockLayersArr, sectionCount, bareMinSurfaceY, bareMaxSurfaceY, collapseBelowSec, uniformHolder
        );
        return encoder.finalizeSyntheticWire(buf, idLen);
    }

    /** Register-resident uniform-biome surface pass (zero per-column lookups, zero switches). */
    private static long applyUniformSurface(
        byte[] mat, int[] surfaceY, int[] solidTopY,
        int baseX, int baseZ, int bandMinY, int bandTopY, int seaLevel, BiomeFastSpec sp
    ) {
        byte topId = sp.topId, subId = sp.subId, deepId = sp.deepId;
        byte uwTopId = sp.uwTopId, uwSubId = sp.uwSubId;
        boolean placeSnow = sp.placeSnow, freezeIce = sp.freezeIce;
        int minS = Integer.MAX_VALUE, maxS = Integer.MIN_VALUE, minSolid = Integer.MAX_VALUE;

        for (int z = 0; z < 16; z++) {
            int row = z << 4;
            int bz = baseZ + z;
            for (int x = 0; x < 16; x++) {
                int col = row | x;
                int topStone = solidTopY[col];
                int sy = surfaceY[col];
                if (topStone < minSolid) minSolid = topStone;
                if (topStone >= bandMinY) {
                    int depth = 3 + (mixHash(baseX + x, bz) & 1);
                    if (sy <= topStone + 1) {
                        int topRy = topStone - bandMinY;
                        mat[(topRy << 8) | col] = topId;
                        int minSub = Math.max(bandMinY, topStone - depth);
                        for (int y = topStone - 1; y >= minSub; y--) {
                            int idx = ((y - bandMinY) << 8) | col;
                            if (mat[idx] == MAT_STONE) mat[idx] = subId; else break;
                        }
                        if (deepId != 0) {
                            int minDeep = Math.max(bandMinY, minSub - 3);
                            for (int y = minSub - 1; y >= minDeep; y--) {
                                int idx = ((y - bandMinY) << 8) | col;
                                if (mat[idx] == MAT_STONE) mat[idx] = deepId; else break;
                            }
                        }
                        if (placeSnow && topStone + 1 < bandTopY) {
                            int snowIdx = ((topRy + 1) << 8) | col;
                            if (mat[snowIdx] == MAT_AIR) {
                                mat[snowIdx] = MAT_SNOW;
                                sy = topStone + 2;
                                surfaceY[col] = sy;
                            }
                        }
                    } else {
                        mat[((topStone - bandMinY) << 8) | col] = uwTopId;
                        int minSub = Math.max(bandMinY, topStone - depth);
                        for (int y = topStone - 1; y >= minSub; y--) {
                            int idx = ((y - bandMinY) << 8) | col;
                            if (mat[idx] == MAT_STONE) mat[idx] = uwSubId; else break;
                        }
                        if (freezeIce && sy == seaLevel && seaLevel - 1 >= bandMinY) {
                            int iceIdx = (((seaLevel - 1) - bandMinY) << 8) | col;
                            if (mat[iceIdx] == MAT_WATER) mat[iceIdx] = MAT_ICE;
                        }
                    }
                }
                if (sy < minS) minS = sy;
                if (sy > maxS) maxS = sy;
            }
        }
        return (minS & 0xFFFFL) | ((maxS & 0xFFFFL) << 16) | ((minSolid & 0xFFFFL) << 32);
    }

    private static long applyMultiBiomeSurface(
        byte[] mat, int[] surfaceY, int[] solidTopY,
        int baseX, int baseZ, int bandMinY, int bandTopY, int seaLevel, BiomeFastSpec[] colSpecs
    ) {
        int minS = Integer.MAX_VALUE, maxS = Integer.MIN_VALUE, minSolid = Integer.MAX_VALUE;
        for (int z = 0; z < 16; z++) {
            int row = z << 4;
            int qzRow = (z >> 2) << 2;
            int bz = baseZ + z;
            for (int x = 0; x < 16; x++) {
                int col = row | x;
                int topStone = solidTopY[col];
                int sy = surfaceY[col];
                if (topStone < minSolid) minSolid = topStone;
                if (topStone >= bandMinY) {
                    BiomeFastSpec sp = colSpecs[qzRow | (x >> 2)];
                    int depth = 3 + (mixHash(baseX + x, bz) & 1);
                    if (sy <= topStone + 1) {
                        int topRy = topStone - bandMinY;
                        mat[(topRy << 8) | col] = sp.topId;
                        int minSub = Math.max(bandMinY, topStone - depth);
                        for (int y = topStone - 1; y >= minSub; y--) {
                            int idx = ((y - bandMinY) << 8) | col;
                            if (mat[idx] == MAT_STONE) mat[idx] = sp.subId; else break;
                        }
                        if (sp.deepId != 0) {
                            int minDeep = Math.max(bandMinY, minSub - 3);
                            for (int y = minSub - 1; y >= minDeep; y--) {
                                int idx = ((y - bandMinY) << 8) | col;
                                if (mat[idx] == MAT_STONE) mat[idx] = sp.deepId; else break;
                            }
                        }
                        if (sp.placeSnow && topStone + 1 < bandTopY) {
                            int snowIdx = ((topRy + 1) << 8) | col;
                            if (mat[snowIdx] == MAT_AIR) {
                                mat[snowIdx] = MAT_SNOW;
                                sy = topStone + 2;
                                surfaceY[col] = sy;
                            }
                        }
                    } else {
                        mat[((topStone - bandMinY) << 8) | col] = sp.uwTopId;
                        int minSub = Math.max(bandMinY, topStone - depth);
                        for (int y = topStone - 1; y >= minSub; y--) {
                            int idx = ((y - bandMinY) << 8) | col;
                            if (mat[idx] == MAT_STONE) mat[idx] = sp.uwSubId; else break;
                        }
                        if (sp.freezeIce && sy == seaLevel && seaLevel - 1 >= bandMinY) {
                            int iceIdx = (((seaLevel - 1) - bandMinY) << 8) | col;
                            if (mat[iceIdx] == MAT_WATER) mat[iceIdx] = MAT_ICE;
                        }
                    }
                }
                if (sy < minS) minS = sy;
                if (sy > maxS) maxS = sy;
            }
        }
        return (minS & 0xFFFFL) | ((maxS & 0xFFFFL) << 16) | ((minSolid & 0xFFFFL) << 32);
    }

    /** Fused single pass: buried 6-neighbor occlusion + full 4096-entry histogram count in one scan. */
    private static void occludeAndCountSection(
        byte[] mat, int secOff, int secBottomY, int[] occludeTopY, int maxOccludeY,
        boolean[] buriable, int[] counts
    ) {
        int occLayers = Math.min(16, maxOccludeY - secBottomY);
        for (int ly = 0; ly < occLayers; ly++) {
            int y = secBottomY + ly;
            int lyOff = secOff + (ly << 8);
            // z = 0 border row (never occluded)
            for (int x = 0; x < 16; x++) counts[mat[lyOff | x] & 0xFF]++;
            // z = 1..14 interior rows
            for (int z = 1; z < 15; z++) {
                int colBase = z << 4;
                int zOff = lyOff | colBase;
                counts[mat[zOff] & 0xFF]++;
                for (int x = 1; x < 15; x++) {
                    int m = mat[zOff | x] & 0xFF;
                    if (m != MAT_STONE && y < occludeTopY[colBase | x] && buriable[m]) {
                        mat[zOff | x] = MAT_STONE;
                        counts[MAT_STONE]++;
                    } else {
                        counts[m]++;
                    }
                }
                counts[mat[zOff | 15] & 0xFF]++;
            }
            // z = 15 border row (never occluded)
            int lastRow = lyOff | 240;
            for (int x = 0; x < 16; x++) counts[mat[lastRow | x] & 0xFF]++;
        }
        for (int i = occLayers << 8; i < 4096; i++) {
            counts[mat[secOff + i] & 0xFF]++;
        }
    }

    /**
     * Exact 1x1 trilinear interpolation of chunk {@code (cx, cz)} from its 4x4 Macro-Tile coarse density grid
     * into {@code mat[((y - bandMinY) << 8) | (z << 4) | x]}, with sign-uniform cell fast paths.
     */
    static void interpolateChunk(
        int cx, int cz, MacroDensitySampler.TileData tile,
        byte[] mat, int[] surfaceY, int[] solidTopY,
        int bandMinY, int bandMaxY, int seaLevel
    ) {
        int cellXz = tile.cellSizeXz;
        int cellY = tile.cellSizeY;
        int cellsXz = 16 / cellXz;
        int cellsY = (bandMaxY - bandMinY) / cellY;
        int baseIx = (cx & 3) * cellsXz;
        int baseIz = (cz & 3) * cellsXz;
        int sizeX = tile.sizeX;
        int sizeY = tile.sizeY;
        float[] coarse = tile.coarseDensity;
        float invXz = 1.0F / cellXz;
        float invY = 1.0F / cellY;

        for (int czCell = 0; czCell < cellsXz; czCell++) {
            int iz0 = baseIz + czCell;
            int zBase = czCell * cellXz;
            int zRow0 = iz0 * sizeX;
            int zRow1 = (iz0 + 1) * sizeX;
            for (int cxCell = 0; cxCell < cellsXz; cxCell++) {
                int ix0 = baseIx + cxCell;
                int xBase = cxCell * cellXz;
                int col00 = (zRow0 + ix0) * sizeY;
                int col10 = (zRow0 + ix0 + 1) * sizeY;
                int col01 = (zRow1 + ix0) * sizeY;
                int col11 = (zRow1 + ix0 + 1) * sizeY;

                for (int cyCell = 0; cyCell < cellsY; cyCell++) {
                    float c000 = coarse[col00 + cyCell];
                    float c010 = coarse[col00 + cyCell + 1];
                    float c100 = coarse[col10 + cyCell];
                    float c110 = coarse[col10 + cyCell + 1];
                    float c001 = coarse[col01 + cyCell];
                    float c011 = coarse[col01 + cyCell + 1];
                    float c101 = coarse[col11 + cyCell];
                    float c111 = coarse[col11 + cyCell + 1];

                    int ryBase = cyCell * cellY;
                    int wyBase = bandMinY + ryBase;
                    int wyTop = wyBase + cellY;

                    if (c000 > 0.0F && c100 > 0.0F && c010 > 0.0F && c110 > 0.0F
                        && c001 > 0.0F && c101 > 0.0F && c011 > 0.0F && c111 > 0.0F) {
                        fillUniformCell(mat, xBase, ryBase, zBase, cellXz, cellY, (byte) MAT_STONE);
                        int topSolid = wyTop - 1;
                        for (int dz = 0; dz < cellXz; dz++) {
                            int row = (zBase + dz) << 4;
                            for (int dx = 0; dx < cellXz; dx++) {
                                int col = row | (xBase + dx);
                                if (topSolid > solidTopY[col]) solidTopY[col] = topSolid;
                                if (wyTop > surfaceY[col]) surfaceY[col] = wyTop;
                            }
                        }
                        continue;
                    }
                    if (c000 <= 0.0F && c100 <= 0.0F && c010 <= 0.0F && c110 <= 0.0F
                        && c001 <= 0.0F && c101 <= 0.0F && c011 <= 0.0F && c111 <= 0.0F) {
                        if (wyBase >= seaLevel) {
                            fillUniformCell(mat, xBase, ryBase, zBase, cellXz, cellY, (byte) MAT_AIR);
                        } else if (wyTop <= seaLevel) {
                            fillUniformCell(mat, xBase, ryBase, zBase, cellXz, cellY, (byte) MAT_WATER);
                            for (int dz = 0; dz < cellXz; dz++) {
                                int row = (zBase + dz) << 4;
                                for (int dx = 0; dx < cellXz; dx++) {
                                    int col = row | (xBase + dx);
                                    if (wyTop > surfaceY[col]) surfaceY[col] = wyTop;
                                }
                            }
                        } else {
                            int waterLayers = seaLevel - wyBase;
                            fillUniformCell(mat, xBase, ryBase, zBase, cellXz, waterLayers, (byte) MAT_WATER);
                            fillUniformCell(mat, xBase, ryBase + waterLayers, zBase, cellXz, cellY - waterLayers, (byte) MAT_AIR);
                            for (int dz = 0; dz < cellXz; dz++) {
                                int row = (zBase + dz) << 4;
                                for (int dx = 0; dx < cellXz; dx++) {
                                    int col = row | (xBase + dx);
                                    if (seaLevel > surfaceY[col]) surfaceY[col] = seaLevel;
                                }
                            }
                        }
                        continue;
                    }

                    trilinearFillCell(
                        mat, surfaceY, solidTopY,
                        xBase, ryBase, zBase, wyBase, cellXz, cellY, invXz, invY, seaLevel,
                        c000, c100, c010, c110, c001, c101, c011, c111
                    );
                }
            }
        }
    }

    static void trilinearFillCell(
        byte[] mat, int[] surfaceY, int[] solidTopY,
        int xBase, int ryBase, int zBase, int wyBase,
        int cellXz, int cellY, float invXz, float invY, int seaLevel,
        float c000, float c100, float c010, float c110,
        float c001, float c101, float c011, float c111
    ) {
        float d00y = (c010 - c000) * invY;
        float d10y = (c110 - c100) * invY;
        float d01y = (c011 - c001) * invY;
        float d11y = (c111 - c101) * invY;
        for (int dy = 0; dy < cellY; dy++) {
            float y00 = c000 + dy * d00y;
            float y10 = c100 + dy * d10y;
            float y01 = c001 + dy * d01y;
            float y11 = c101 + dy * d11y;
            float dz0 = (y01 - y00) * invXz;
            float dz1 = (y11 - y10) * invXz;
            int wy = wyBase + dy;
            int yOff = (ryBase + dy) << 8;
            byte negMat = wy < seaLevel ? (byte) MAT_WATER : (byte) MAT_AIR;
            boolean belowSea = wy < seaLevel;
            for (int dz = 0; dz < cellXz; dz++) {
                float x0 = y00 + dz * dz0;
                float x1 = y10 + dz * dz1;
                float dxStep = (x1 - x0) * invXz;
                int zRow = (zBase + dz) << 4;
                int yzOff = yOff | zRow;
                for (int dx = 0; dx < cellXz; dx++) {
                    float val = x0 + dx * dxStep;
                    int lx = xBase + dx;
                    if (val > 0.0F) {
                        mat[yzOff | lx] = MAT_STONE;
                        int col = zRow | lx;
                        if (wy > solidTopY[col]) solidTopY[col] = wy;
                        if (wy + 1 > surfaceY[col]) surfaceY[col] = wy + 1;
                    } else {
                        mat[yzOff | lx] = negMat;
                        if (belowSea) {
                            int col = zRow | lx;
                            if (wy + 1 > surfaceY[col]) surfaceY[col] = wy + 1;
                        }
                    }
                }
            }
        }
    }

    private static void fillUniformCell(byte[] mat, int xBase, int ryBase, int zBase, int cellXz, int layers, byte val) {
        for (int dy = 0; dy < layers; dy++) {
            int yOff = (ryBase + dy) << 8;
            for (int dz = 0; dz < cellXz; dz++) {
                int yzOff = yOff | ((zBase + dz) << 4) | xBase;
                for (int dx = 0; dx < cellXz; dx++) mat[yzOff + dx] = val;
            }
        }
    }

    private static boolean sectionHasNoAirOrFluid(byte[] mat, int secOff) {
        for (int i = 0; i < 4096; i++) {
            byte m = mat[secOff + i];
            if (m == MAT_AIR || m == MAT_WATER) return false;
        }
        return true;
    }

    /**
     * Direct protocol serialization of a 16x16x16 block section matching {@code LevelChunkSection.write}
     * bit-for-bit: {@code short nonEmpty, short fluid, byte bits, palette, fixed-size big-endian longs}.
     */
    static void writeSectionBlocks(
        ByteBuf out, byte[] mat, int secOff,
        int[] globalIds, boolean[] isFluid, int matCount,
        int[] counts, int[] order, int[] remap
    ) {
        int nonEmpty = 4096 - counts[0];
        int fluidCount = 0;
        int active = 0;
        for (int m = 0; m < matCount; m++) {
            int c = counts[m];
            if (c > 0) {
                order[active++] = m;
                if (isFluid[m]) fluidCount += c;
            }
        }

        out.writeShort(nonEmpty);
        out.writeShort(fluidCount);

        if (active <= 1) {
            out.writeByte(0);
            VarInt.write(out, globalIds[active == 0 ? 0 : order[0]]);
            return;
        }

        for (int i = 1; i < active; i++) {
            int key = order[i], keyCount = counts[key], j = i - 1;
            while (j >= 0 && counts[order[j]] < keyCount) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = key;
        }

        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(active - 1));
        out.writeByte(bits);
        VarInt.write(out, active);
        for (int k = 0; k < active; k++) {
            int m = order[k];
            VarInt.write(out, globalIds[m]);
            remap[m] = k;
        }

        if (bits == 4) {
            for (int i = 0; i < 4096; i += 16) {
                int p = secOff + i;
                long word = ((long) remap[mat[p] & 0xFF])
                    | (((long) remap[mat[p + 1] & 0xFF]) << 4)
                    | (((long) remap[mat[p + 2] & 0xFF]) << 8)
                    | (((long) remap[mat[p + 3] & 0xFF]) << 12)
                    | (((long) remap[mat[p + 4] & 0xFF]) << 16)
                    | (((long) remap[mat[p + 5] & 0xFF]) << 20)
                    | (((long) remap[mat[p + 6] & 0xFF]) << 24)
                    | (((long) remap[mat[p + 7] & 0xFF]) << 28)
                    | (((long) remap[mat[p + 8] & 0xFF]) << 32)
                    | (((long) remap[mat[p + 9] & 0xFF]) << 36)
                    | (((long) remap[mat[p + 10] & 0xFF]) << 40)
                    | (((long) remap[mat[p + 11] & 0xFF]) << 44)
                    | (((long) remap[mat[p + 12] & 0xFF]) << 48)
                    | (((long) remap[mat[p + 13] & 0xFF]) << 52)
                    | (((long) remap[mat[p + 14] & 0xFF]) << 56)
                    | (((long) remap[mat[p + 15] & 0xFF]) << 60);
                out.writeLong(word);
            }
            return;
        }

        int valuesPerLong = 64 / bits;
        int totalLongs = (4096 + valuesPerLong - 1) / valuesPerLong;
        int idx = 0;
        for (int w = 0; w < totalLongs; w++) {
            long word = 0L;
            int end = Math.min(4096, idx + valuesPerLong);
            for (int sh = 0; idx < end; idx++, sh += bits) {
                word |= ((long) remap[mat[secOff + idx] & 0xFF]) << sh;
            }
            out.writeLong(word);
        }
    }

    static void writeProjectedBiomes(ByteBuf out, int[] biomeIds16, int[] uniqueIds, int uniqueCount) {
        if (uniqueCount <= 1) {
            out.writeByte(0);
            VarInt.write(out, uniqueIds[0]);
            return;
        }
        int bits = uniqueCount <= 2 ? 1 : (uniqueCount <= 4 ? 2 : 3);
        out.writeByte(bits);
        VarInt.write(out, uniqueCount);
        for (int i = 0; i < uniqueCount; i++) VarInt.write(out, uniqueIds[i]);
        int[] slot16 = new int[16];
        for (int q = 0; q < 16; q++) {
            int id = biomeIds16[q];
            int slot = 0;
            for (int u = 0; u < uniqueCount; u++) {
                if (uniqueIds[u] == id) { slot = u; break; }
            }
            slot16[q] = slot;
        }
        int valuesPerLong = 64 / bits;
        int totalLongs = (64 + valuesPerLong - 1) / valuesPerLong;
        int idx = 0;
        for (int w = 0; w < totalLongs; w++) {
            long word = 0L;
            int end = Math.min(64, idx + valuesPerLong);
            for (int sh = 0; idx < end; idx++, sh += bits) {
                word |= ((long) slot16[idx & 15]) << sh;
            }
            out.writeLong(word);
        }
    }

    private BiomeFastSpec specFor(Holder<Biome> holder) {
        Biome biome = holder.value();
        BiomeFastSpec cached = biomeSpecCache.get(biome);
        if (cached != null) return cached;
        BiomeFastSpec built = buildBiomeSpec(holder, biome);
        BiomeFastSpec raced = biomeSpecCache.putIfAbsent(biome, built);
        return raced != null ? raced : built;
    }

    private BiomeFastSpec buildBiomeSpec(Holder<Biome> holder, Biome biome) {
        Optional<ResourceKey<Biome>> keyOpt = holder.unwrapKey();
        if (keyOpt.isEmpty()) return BiomeFastSpec.UNSUPPORTED;
        var id = keyOpt.get().identifier();
        if (!"minecraft".equals(id.getNamespace())) return BiomeFastSpec.UNSUPPORTED;

        byte topId, subId, deepId = 0, uwTopId, uwSubId;
        boolean placeSnow = false, freezeIce = false;
        switch (id.getPath()) {
            case "plains", "sunflower_plains", "meadow",
                 "forest", "flower_forest", "birch_forest", "old_growth_birch_forest", "dark_forest",
                 "taiga", "jungle", "sparse_jungle", "bamboo_jungle",
                 "savanna", "savanna_plateau", "cherry_grove", "pale_garden",
                 "swamp", "river" -> {
                topId = MAT_GRASS; subId = MAT_DIRT; uwTopId = MAT_DIRT; uwSubId = MAT_DIRT;
            }
            case "ocean", "deep_ocean", "cold_ocean", "deep_cold_ocean" -> {
                topId = MAT_GRASS; subId = MAT_DIRT; uwTopId = MAT_GRAVEL; uwSubId = MAT_GRAVEL;
            }
            case "warm_ocean", "lukewarm_ocean", "deep_lukewarm_ocean" -> {
                topId = MAT_GRASS; subId = MAT_DIRT; uwTopId = MAT_SAND; uwSubId = MAT_SANDSTONE;
            }
            case "desert", "beach" -> {
                topId = MAT_SAND; subId = MAT_SAND; deepId = MAT_SANDSTONE; uwTopId = MAT_SAND; uwSubId = MAT_SANDSTONE;
            }
            case "snowy_plains", "snowy_taiga", "frozen_river" -> {
                topId = MAT_SNOWY_GRASS; subId = MAT_DIRT; uwTopId = MAT_DIRT; uwSubId = MAT_DIRT;
                placeSnow = true; freezeIce = true;
            }
            case "snowy_beach" -> {
                topId = MAT_SAND; subId = MAT_SAND; deepId = MAT_SANDSTONE; uwTopId = MAT_SAND; uwSubId = MAT_SANDSTONE;
                placeSnow = true;
            }
            case "mushroom_fields" -> {
                topId = MAT_MYCELIUM; subId = MAT_DIRT; uwTopId = MAT_DIRT; uwSubId = MAT_DIRT;
            }
            default -> {
                return BiomeFastSpec.UNSUPPORTED;
            }
        }

        FeatureStampLibrary.BiomePlan plan = stampLibrary != null
            ? stampLibrary.planForBiome(biome)
            : FeatureStampLibrary.BiomePlan.EMPTY_SUPPORTED;
        if (!plan.supported) return BiomeFastSpec.UNSUPPORTED;

        int regId = biomeRegistry.getId(biome);
        byte[] wire = new byte[1 + VarInt.getByteSize(regId)];
        wire[0] = 0;
        int pos = 1, v = regId;
        while ((v & ~0x7F) != 0) { wire[pos++] = (byte) ((v & 0x7F) | 0x80); v >>>= 7; }
        wire[pos] = (byte) v;

        return new BiomeFastSpec(true, topId, subId, deepId, uwTopId, uwSubId, placeSnow, freezeIce, plan, regId, wire);
    }

    private void buildCulledSkyLight(
        CompilerScratch cs, SynthScratch pool, byte[] mat, int bandMinY, int bandTopY,
        int[] surfaceY, int minSurfaceY, int maxSurfaceY, int collapseBelowSec
    ) {
        if (maxSurfaceY >= worldTopY) {
            cs.skyMask.set(sectionCount + 1);
            cs.skyLayers.add(FULL_SKY_BYTES);
        }
        int waterLightFloor = Math.max(minY, minSurfaceY - 15);
        int highestSkySection = -1;
        for (int i = 0; i < sectionCount; i++) {
            int secBottom = (minSectionY + i) << 4;
            int secTop = secBottom + 15;
            if (secBottom >= maxSurfaceY) continue;
            if (secTop < waterLightFloor) {
                cs.darkSky.set(i + 1);
                highestSkySection = i;
                continue;
            }
            boolean hasWater = i >= collapseBelowSec && secBottom >= bandMinY && secBottom < bandTopY && cs.secHasWater[i];
            if (secTop < minSurfaceY && !hasWater) {
                cs.darkSky.set(i + 1);
                highestSkySection = i;
                continue;
            }

            int fullAirStartY = Math.min(16, Math.max(0, maxSurfaceY - secBottom));
            DataLayer layer = null;
            byte[] data = null;
            if (fullAirStartY < 16) {
                int split = fullAirStartY << 7;
                layer = pool.borrowSkyLayer(i, sectionCount, split);
                data = layer.getData();
                Arrays.fill(data, split, 2048, (byte) 0xFF);
            }
            if (!hasWater) {
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    for (int x = 0; x < 16; x++) {
                        int localStart = surfaceY[row | x] - secBottom;
                        if (localStart < 0) localStart = 0;
                        if (localStart < fullAirStartY) {
                            if (data == null) {
                                layer = pool.borrowSkyLayer(i, sectionCount, 2048);
                                data = layer.getData();
                            }
                            fillSkyColumn15(data, row | x, localStart, fullAirStartY);
                        }
                    }
                }
            } else {
                int secOff = (secBottom - bandMinY) << 8;
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    for (int x = 0; x < 16; x++) {
                        int col = row | x;
                        int sy = surfaceY[col];
                        int localStart = sy - secBottom;
                        if (localStart < 0) localStart = 0;
                        if (localStart < fullAirStartY) {
                            if (data == null) {
                                layer = pool.borrowSkyLayer(i, sectionCount, 2048);
                                data = layer.getData();
                            }
                            fillSkyColumn15(data, col, localStart, fullAirStartY);
                        }
                        if (localStart > 0) {
                            int topLocal = Math.min(15, localStart - 1);
                            int depthAtTop = (sy - 1) - (secBottom + topLocal);
                            if (depthAtTop >= 0 && depthAtTop < 14
                                && (mat[secOff | (topLocal << 8) | col] & 0xFF) == MAT_WATER) {
                                if (data == null) {
                                    layer = pool.borrowSkyLayer(i, sectionCount, 2048);
                                    data = layer.getData();
                                }
                                for (int ly = topLocal; ly >= 0; ly--) {
                                    int light = 14 - ((sy - 1) - (secBottom + ly));
                                    if (light <= 0 || (mat[secOff | (ly << 8) | col] & 0xFF) != MAT_WATER) break;
                                    layer.set(x, ly, z, light);
                                }
                            }
                        }
                    }
                }
            }
            if (layer == null) cs.darkSky.set(i + 1);
            else { cs.skyMask.set(i + 1); cs.skyLayers.add(layer.getData()); }
            highestSkySection = i;
        }
        if (highestSkySection < 0 && maxSurfaceY > minY) {
            int anchor = Math.min(sectionCount - 1, Math.max(0, ((maxSurfaceY - 1) >> 4) - minSectionY));
            cs.darkSky.set(anchor + 1);
        }
    }

    private DataLayer[] buildBlockLight(
        CompilerScratch cs, SynthScratch pool,
        byte[] mat, int bandMinY, int bandTopY, int collapseBelowSec
    ) {
        if (cs.blockLayerRefs.length < sectionCount + 2) cs.blockLayerRefs = new DataLayer[sectionCount + 2];
        DataLayer[] layers = cs.blockLayerRefs;
        Arrays.fill(layers, 0, sectionCount + 2, null);
        int[] queue = pool.lightQueue;
        int tail = 0, maxQ = queue.length;

        if (cs.anyEmitter) {
            byte[] emitTable = cs.lightEmission;
            for (int si = Math.max(0, collapseBelowSec); si < sectionCount && tail < maxQ; si++) {
                int secBottom = (minSectionY + si) << 4;
                if (secBottom < bandMinY || secBottom >= bandTopY) continue;
                int secOff = (secBottom - bandMinY) << 8;
                for (int i = 0; i < 4096 && tail < maxQ; i++) {
                    int emit = emitTable[mat[secOff + i] & 0xFF] & 0xFF;
                    if (emit <= 0) continue;
                    int ly = i >>> 8, z = (i >>> 4) & 15, x = i & 15;
                    DataLayer dl = ensureFlatBlockLayer(layers, si, pool);
                    if (emit > dl.get(x, ly, z)) {
                        dl.set(x, ly, z, emit);
                        if (emit > 1) queue[tail++] = SyntheticLighting.packBfsEntry(SyntheticLighting.DIR_NONE, emit, si, ly, z, x);
                    }
                }
            }
        }

        if (pool.neighborHasLightHalo && tail < maxQ) {
            tail = seedFlatNeighbor(cs, pool, layers, ChunkBorderIndex.DIR_N, ChunkBorderIndex.DIR_S, true, 15, 0, SyntheticLighting.DIR_NEG_Z, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ);
            tail = seedFlatNeighbor(cs, pool, layers, ChunkBorderIndex.DIR_S, ChunkBorderIndex.DIR_N, true, 0, 15, SyntheticLighting.DIR_POS_Z, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ);
            tail = seedFlatNeighbor(cs, pool, layers, ChunkBorderIndex.DIR_W, ChunkBorderIndex.DIR_E, false, 15, 0, SyntheticLighting.DIR_NEG_X, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ);
            tail = seedFlatNeighbor(cs, pool, layers, ChunkBorderIndex.DIR_E, ChunkBorderIndex.DIR_W, false, 0, 15, SyntheticLighting.DIR_POS_X, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ);
        }

        int head = 0;
        while (head < tail) {
            int entry = queue[head++];
            int skipDir = (entry >>> 22) & 7, nextLevel = ((entry >>> 18) & 15) - 1;
            if (nextLevel <= 0) continue;
            int si = (entry >>> 12) & 63, ly = (entry >>> 8) & 15, z = (entry >>> 4) & 15, x = entry & 15;
            if (skipDir != SyntheticLighting.DIR_NEG_X && x > 0) tail = trySpreadFlat(cs, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x - 1, ly, z, nextLevel, SyntheticLighting.DIR_POS_X);
            if (skipDir != SyntheticLighting.DIR_POS_X && x < 15) tail = trySpreadFlat(cs, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x + 1, ly, z, nextLevel, SyntheticLighting.DIR_NEG_X);
            if (skipDir != SyntheticLighting.DIR_NEG_Z && z > 0) tail = trySpreadFlat(cs, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x, ly, z - 1, nextLevel, SyntheticLighting.DIR_POS_Z);
            if (skipDir != SyntheticLighting.DIR_POS_Z && z < 15) tail = trySpreadFlat(cs, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x, ly, z + 1, nextLevel, SyntheticLighting.DIR_NEG_Z);
            if (skipDir != SyntheticLighting.DIR_NEG_Y) {
                if (ly > 0) tail = trySpreadFlat(cs, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x, ly - 1, z, nextLevel, SyntheticLighting.DIR_POS_Y);
                else if (si > 0) tail = trySpreadFlat(cs, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si - 1, x, 15, z, nextLevel, SyntheticLighting.DIR_POS_Y);
            }
            if (skipDir != SyntheticLighting.DIR_POS_Y) {
                if (ly < 15) tail = trySpreadFlat(cs, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x, ly + 1, z, nextLevel, SyntheticLighting.DIR_NEG_Y);
                else if (si + 1 < sectionCount) tail = trySpreadFlat(cs, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si + 1, x, 0, z, nextLevel, SyntheticLighting.DIR_NEG_Y);
            }
        }

        boolean any = false;
        for (int i = 0; i < sectionCount + 2; i++) {
            DataLayer dl = layers[i];
            if (dl != null) {
                cs.blockMask.set(i);
                cs.blockLayers.add(dl.getData());
                any = true;
            }
        }
        return any ? layers : null;
    }

    private int seedFlatNeighbor(
        CompilerScratch cs, SynthScratch sc, DataLayer[] layers,
        int dir, int neighborFace, boolean scanX, int nFixed, int ourFixed, int skipDir,
        byte[] mat, int bandMinY, int bandTopY, int collapseBelowSec,
        int[] queue, int tail, int maxQ
    ) {
        if (tail >= maxQ) return tail;
        LevelChunk real = sc.realNeighbors[dir];
        if (real != null) {
            var nibbles = NmsBridge.INSTANCE.blockNibbles(real);
            if (nibbles == null) return tail;
            for (int si = Math.max(0, collapseBelowSec); si < sectionCount && tail < maxQ; si++) {
                int idx = si + 1;
                if (idx >= nibbles.length) continue;
                var swmr = nibbles[idx];
                if (swmr == null || swmr.isNullNibbleVisible()) continue;
                for (int ly = 0; ly < 16 && tail < maxQ; ly++) {
                    for (int u = 0; u < 16 && tail < maxQ; u++) {
                        int nLvl = scanX ? swmr.getVisible(u, ly, nFixed) : swmr.getVisible(nFixed, ly, u);
                        if (nLvl >= 2) {
                            tail = trySpreadFlat(cs, sc, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ,
                                si, scanX ? u : ourFixed, ly, scanX ? ourFixed : u, nLvl - 1, skipDir);
                        }
                    }
                }
            }
            return tail;
        }
        ChunkBorderIndex.BorderSummary summary = sc.synthNeighbors[dir];
        if (summary == null || !summary.hasLightHalo()) return tail;
        int[] halo = summary.lightOnFace(neighborFace);
        if (halo == null) return tail;
        for (int i = 0; i < halo.length && tail < maxQ; i++) {
            int packed = halo[i];
            int si = packed >>> 12;
            if (si < collapseBelowSec || si >= sectionCount) continue;
            int ly = (packed >>> 8) & 15;
            int u = (packed >>> 4) & 15;
            int nextLvl = (packed & 15) - 1;
            if (nextLvl <= 0) continue;
            tail = trySpreadFlat(cs, sc, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ,
                si, scanX ? u : ourFixed, ly, scanX ? ourFixed : u, nextLvl, skipDir);
        }
        return tail;
    }

    private int trySpreadFlat(
        CompilerScratch cs, SynthScratch pool, DataLayer[] layers,
        byte[] mat, int bandMinY, int bandTopY, int collapseBelowSec,
        int[] queue, int tail, int maxQ,
        int si, int x, int ly, int z, int nextLevel, int skipDir
    ) {
        if (si < collapseBelowSec) return tail;
        int wy = ((minSectionY + si) << 4) + ly;
        if (wy >= bandMinY && wy < bandTopY) {
            if (cs.isOccluding[mat[((wy - bandMinY) << 8) | (z << 4) | x] & 0xFF]) return tail;
        }
        DataLayer dl = ensureFlatBlockLayer(layers, si, pool);
        if (dl.get(x, ly, z) >= nextLevel) return tail;
        dl.set(x, ly, z, nextLevel);
        if (nextLevel > 1 && tail < maxQ) {
            queue[tail++] = SyntheticLighting.packBfsEntry(skipDir, nextLevel, si, ly, z, x);
        }
        return tail;
    }

    private DataLayer ensureFlatBlockLayer(DataLayer[] layers, int si, SynthScratch pool) {
        DataLayer dl = layers[si + 1];
        if (dl == null) {
            dl = pool.borrowBlockLayer(si, sectionCount);
            layers[si + 1] = dl;
        }
        return dl;
    }

    private static void fillSkyColumn15(byte[] data, int col, int startY, int endY) {
        byte mask = (col & 1) == 0 ? (byte) 0x0F : (byte) 0xF0;
        int colHalf = col >>> 1;
        for (int idx = (startY << 7) | colHalf, end = (endY << 7) | colHalf; idx < end; idx += 128) {
            data[idx] |= mask;
        }
    }

    private static int mixHash(int x, int z) {
        int h = x * 374761393 + z * 668265263;
        h = (h ^ (h >>> 13)) * 1274126177;
        return h ^ (h >>> 16);
    }

    private static byte[] createFullSkyBytes() {
        byte[] b = new byte[2048];
        Arrays.fill(b, (byte) 0xFF);
        return b;
    }
}
