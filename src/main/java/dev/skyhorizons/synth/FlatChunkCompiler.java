package dev.skyhorizons.synth;

import dev.skyhorizons.codec.CanonicalBlockStates;
import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.codec.FlatSectionEncoder;
import dev.skyhorizons.codec.WireCompressor;
import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.FlatSurfaceEngine;
import dev.skyhorizons.nms.MacroDensitySampler;
import dev.skyhorizons.nms.NmsBridge;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Arrays;
import java.util.List;

/**
 * Zero-{@code ProtoChunk} L1-cache flat columnar chunk compiler.
 *
 * <p>Orchestrates {@link DensityRasterizer}, {@link FlatSurfacePalette}, {@link FeatureStampLibrary},
 * {@link FlatSectionEncoder}, and {@link SyntheticLighting} directly over thread-local flat arrays
 * and a reusable {@link RegistryFriendlyByteBuf}.</p>
 */
final class FlatChunkCompiler {
    private static final int MAX_LOCAL_MATERIALS = 250;
    private static final int CANOPY_HEADROOM = 32;

    static final class Scratch {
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
        @SuppressWarnings("unchecked")
        final Holder<Biome>[] colBiomes = new Holder[16];
        final FlatSurfaceEngine.BiomeHandle[] colSurfaceHandles = new FlatSurfaceEngine.BiomeHandle[16];
        final FlatSurfacePalette.BiomeSpec[] uniqueSpecs = new FlatSurfacePalette.BiomeSpec[16];
        final FeatureStampLibrary.BiomePlan[] colPlans = new FeatureStampLibrary.BiomePlan[16];
        final FeatureStampLibrary.BiomePlan[] uniquePlans = new FeatureStampLibrary.BiomePlan[16];
        final int[] biomeIds16 = new int[16];
        final int[] uniqueBiomeIds = new int[16];
        final int[] biomeSlot16 = new int[16];
        final FlatSurfaceEngine.MaterialInterner interner = raw -> (byte) internRaw(raw);

        final int[] counts = new int[256];
        final int[] order = new int[256];
        final int[] remap = new int[256];
        final boolean[] secHasWater = new boolean[64];
        final SyntheticLighting.FlatLightBuffer light = new SyntheticLighting.FlatLightBuffer();

        final ByteBuf sectionBuf = Unpooled.buffer(16384);
        final ByteBuf biomeBuf = Unpooled.buffer(128);
        RegistryFriendlyByteBuf packetBuf;

        void ensureMatCapacity(int height) {
            int needed = height << 8;
            if (mat.length < needed) mat = new byte[needed];
        }

        void resetDynamic(FlatSurfacePalette palette) {
            if (!coreSeeded) {
                palette.seedCoreInto(this);
                coreSeeded = true;
            }
            matCount = FlatSurfacePalette.FIXED_MAT_COUNT;
            anyEmitter = palette.coreAnyEmitter;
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
            for (int i = FlatSurfacePalette.FIXED_MAT_COUNT; i < n; i++) {
                if (states[i] == canon) return i;
            }
            for (int i = 0; i < FlatSurfacePalette.FIXED_MAT_COUNT; i++) {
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
                return FlatSurfacePalette.MAT_STONE;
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

    private static final ScratchPool<Scratch> SCRATCH = ScratchPool.of(Scratch::new, Scratch::close);

    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final SynthTemplates templates;
    private final SyntheticLighting lighting;
    private final ChunkBorderIndex borderIndex;
    private final FlatSurfaceEngine surfaceEngine;
    private final FeatureStampLibrary stampLibrary;
    private final FlatSurfacePalette surfacePalette;

    private final int minY, worldHeight, worldTopY, minSectionY, sectionCount, seaLevel, heightBits;
    private final boolean hasSolidFloor;
    private final byte[] solidStoneBytes;
    private final byte[] airSectionBytes;

    FlatChunkCompiler(
        ServerLevel level,
        ChunkFrameEncoder encoder,
        Registry<Biome> biomeRegistry,
        WorldTopology topology,
        SynthTemplates templates,
        SyntheticLighting lighting,
        ChunkBorderIndex borderIndex,
        FlatSurfaceEngine surfaceEngine,
        MacroFeatureDecorator decorator
    ) {
        this.level = level;
        this.encoder = encoder;
        this.templates = templates;
        this.lighting = lighting;
        this.borderIndex = borderIndex;
        this.surfaceEngine = surfaceEngine;
        this.stampLibrary = decorator != null
            ? new FeatureStampLibrary(level, decorator, topology.fallbackBiome())
            : null;
        this.surfacePalette = new FlatSurfacePalette(biomeRegistry, topology, surfaceEngine, stampLibrary);
        this.minY = topology.minY();
        this.worldHeight = topology.worldHeight();
        this.worldTopY = minY + worldHeight;
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.seaLevel = topology.seaLevel();
        this.heightBits = Mth.ceillog2(worldHeight + 1);
        this.hasSolidFloor = topology.hasSolidFloor();
        this.solidStoneBytes = templates.solidStoneBytes;
        this.airSectionBytes = encoder.airSectionBytes();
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

        Scratch cs = SCRATCH.get();
        // 1. Single-pass BiomeSpec resolution straight from TileData (1 map lookup on uniform chunks)
        FlatSurfacePalette.BiomeSpec uniformSpec = null;
        Holder<Biome> uniformHolder = null;
        int uniqueCount;
        if (tile.isUniformBiome()) {
            uniformHolder = tile.biomePalette[0];
            uniformSpec = surfacePalette.specFor(uniformHolder);
            if (!uniformSpec.supported) return null;
            uniqueCount = 1;
        } else {
            int qBaseX = (cx & 3) << 2, qBaseZ = (cz & 3) << 2;
            Holder<Biome>[] tilePal = tile.biomePalette;
            byte[] tBiomes = tile.biomes16x16;
            uniqueCount = 0;
            Holder<Biome> firstHolder = null;
            for (int qz = 0; qz < 4; qz++) {
                int row = qz << 2, tRow = (qBaseZ + qz) << 4;
                for (int qx = 0; qx < 4; qx++) {
                    Holder<Biome> bh = tilePal[tBiomes[tRow | (qBaseX + qx)] & 0xFF];
                    FlatSurfacePalette.BiomeSpec sp = surfacePalette.specFor(bh);
                    if (!sp.supported) return null;
                    int qIdx = row | qx;
                    cs.colBiomes[qIdx] = bh;
                    cs.colSurfaceHandles[qIdx] = sp.surfaceHandle;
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

        // 2. Initialize thread-local byte[] mat & exact 1x1 trilinear rasterization
        cs.ensureMatCapacity(totalHeight);
        cs.resetDynamic(surfacePalette);
        byte[] mat = cs.mat;
        int densityHeight = bandMaxY - bandMinY;
        if (totalHeight > densityHeight) {
            Arrays.fill(mat, densityHeight << 8, totalHeight << 8, (byte) 0);
        }
        int[] surfaceY = cs.surfaceY;
        int[] solidTopY = cs.solidTopY;
        Arrays.fill(surfaceY, bandMinY);
        Arrays.fill(solidTopY, bandMinY - 1);

        DensityRasterizer.rasterizeChunk(cx, cz, tile, mat, surfaceY, solidTopY, bandMinY, bandMaxY, seaLevel);

        // Precompute buried 6-neighbor occlusion envelope from bare solidTopY once so BOTH
        // generic surface coating (skip buried voxels) and section compaction reuse it.
        int maxOccludeY = FlatSectionEncoder.computeOccludeEnvelope(solidTopY, 1, cs.occludeTopY);

        // 3. Generic zero-ProtoChunk surface painting via pruned MaterialRule AST + Moonrise buffers
        long surfBounds = uniformSpec != null
            ? surfaceEngine.paintUniform(
                cx, cz, uniformHolder, uniformSpec.surfaceHandle,
                mat, surfaceY, solidTopY, cs.occludeTopY, bandMinY, bandTopY, seaLevel, cs.interner
            )
            : surfaceEngine.paintMultiBiome(
                cx, cz, cs.colBiomes, cs.colSurfaceHandles,
                mat, surfaceY, solidTopY, cs.occludeTopY, bandMinY, bandTopY, seaLevel, cs.interner
            );
        int bareMinSurfaceY = (short) surfBounds;
        int maxSurfaceY = (short) (surfBounds >>> 16);
        int minSolidTopY = (short) (surfBounds >>> 32);
        int bareMaxSurfaceY = maxSurfaceY;

        // Floating-island / End void short-circuit: all columns empty -> return shared air frame directly.
        if (!hasSolidFloor && maxSurfaceY <= bandMinY && minSolidTopY < bandMinY) {
            return encoder.emptyFrame;
        }
        if (cs.matOverflow) return null;

        // 4. Pre-baked feature stamp blitting + cross-chunk foliage spillover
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
        maxSurfaceY = stitchSpillover(cx, cz, cs, mat, surfaceY, maxSurfaceY, bandMinY, bandTopY);
        if (cs.matOverflow) return null;

        // 5. Solid-floor seal & direct L2 wire section/biome serialization
        int bandStartSec = (bandMinY >> 4) - minSectionY;
        int bandEndSec = Math.min(sectionCount, (bandTopY >> 4) - minSectionY);
        int collapseBelowSec = hasSolidFloor ? resolveSolidSeal(mat, bandMinY, bandStartSec, bandEndSec, minSolidTopY) : 0;

        byte[] singleBiomeWire = uniformSpec != null ? uniformSpec.singleBiomeWire : null;
        ByteBuf projectedBiomeBuf = singleBiomeWire == null ? encodeProjectedBiomes(cx, cz, tile, cs, sc, uniqueCount) : null;
        encodeSections(cs, mat, bandMinY, bandTopY, maxSurfaceY, collapseBelowSec, maxOccludeY, singleBiomeWire, projectedBiomeBuf);

        // 6. Assemble packet + unified flat sky/block lighting + publish border summary
        RegistryFriendlyByteBuf buf = cs.borrowPacketBuf(encoder);
        buf.writeVarInt(encoder.packetId());
        int idLen = buf.writerIndex();
        buf.writeInt(cx).writeInt(cz);
        buf.writeVarInt(1);
        Heightmap.Types.STREAM_CODEC.encode(buf, Heightmap.Types.WORLD_SURFACE);
        ByteBufCodecs.LONG_ARRAY.encode(buf, sc.packHeightmapPooled(surfaceY, minY, worldHeight, heightBits));
        buf.writeVarInt(cs.sectionBuf.readableBytes());
        buf.writeBytes(cs.sectionBuf);
        buf.writeVarInt(0);

        SyntheticLighting.FlatLightBuffer lightBuf = cs.light;
        lightBuf.reset();
        lighting.fillFlatSkyLight(
            lightBuf, sc, mat, bandMinY, bandTopY, surfaceY,
            bareMinSurfaceY, maxSurfaceY, collapseBelowSec, cs.secHasWater, FlatSurfacePalette.MAT_WATER
        );
        boolean hasNeighborLight = borderIndex.probeLightNeighborsFast(level, cx, cz, sc);
        DataLayer[] blockLayersArr = (cs.anyEmitter || hasNeighborLight)
            ? lighting.fillFlatBlockLight(
                lightBuf, sc, mat, bandMinY, bandTopY, collapseBelowSec,
                cs.anyEmitter, cs.lightEmission, cs.isOccluding
            )
            : null;
        NmsBridge.INSTANCE.writeLight(
            buf, lightBuf.skyMask, lightBuf.blockMask, lightBuf.darkSky, lightBuf.darkBlock,
            lightBuf.skyLayers, lightBuf.blockLayers
        );

        // On MC 26.3+ MacroTile owns height/biome estimates across all 16 chunks, so only publish
        // to ChunkBorderIndex when this chunk actually produced block-light layers (zero shard lock for 99% of chunks).
        if (blockLayersArr != null) {
            borderIndex.publishChunk(
                cx, cz, blockLayersArr, sectionCount, bareMinSurfaceY, bareMaxSurfaceY, collapseBelowSec, uniformHolder
            );
        }
        return encoder.finalizeSyntheticWire(buf, idLen);
    }

    private int stitchSpillover(
        int cx, int cz, Scratch cs, byte[] mat, int[] surfaceY, int maxSurfaceY, int bandMinY, int bandTopY
    ) {
        List<ChunkBorderIndex.SpillBlock> spills = borderIndex.takeSpillover(cx, cz);
        if (spills == null) return maxSurfaceY;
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
        return maxSurfaceY;
    }

    private int resolveSolidSeal(byte[] mat, int bandMinY, int bandStartSec, int bandEndSec, int minSolidTopY) {
        int collapseBelowSec = Math.max(0, bandStartSec);
        if (minSolidTopY > minY + 17) {
            int candidate = Math.min(bandEndSec - 1, ((minSolidTopY - 1) >> 4) - minSectionY);
            for (int s = candidate; s >= bandStartSec; s--) {
                int secOff = (((minSectionY + s) << 4) - bandMinY) << 8;
                if (FlatSectionEncoder.sectionHasNoAirOrFluid(mat, secOff, (byte) FlatSurfacePalette.MAT_WATER)) {
                    collapseBelowSec = s;
                    break;
                }
            }
        }
        return collapseBelowSec;
    }

    private ByteBuf encodeProjectedBiomes(
        int cx, int cz, MacroDensitySampler.TileData tile, Scratch cs, SynthScratch sc, int uniqueCount
    ) {
        ByteBuf buf = cs.biomeBuf;
        buf.clear();
        if (uniqueCount <= 8) {
            FlatSectionEncoder.writeProjectedBiomes(buf, cs.biomeIds16, cs.uniqueBiomeIds, uniqueCount, cs.biomeSlot16);
        } else {
            int qBaseX = (cx & 3) << 2, qBaseZ = (cz & 3) << 2;
            for (int qz = 0; qz < 4; qz++) {
                for (int qx = 0; qx < 4; qx++) {
                    sc.biomes4x4[(qz << 2) | qx] = tile.biomeAt(qBaseX + qx, qBaseZ + qz);
                }
            }
            templates.buildProjectedBiomeContainer(sc.biomes4x4).write(new FriendlyByteBuf(buf));
        }
        return buf;
    }

    private void encodeSections(
        Scratch cs, byte[] mat, int bandMinY, int bandTopY, int maxSurfaceY, int collapseBelowSec,
        int maxOccludeY, byte[] singleBiomeWire, ByteBuf projectedBiomeBuf
    ) {
        ByteBuf secBuf = cs.sectionBuf;
        secBuf.clear();
        Arrays.fill(cs.secHasWater, 0, sectionCount, false);
        int matCount = cs.matCount;
        int[] counts = cs.counts;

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
                FlatSectionEncoder.occludeAndCountSection(
                    mat, secOff, secBottomY, cs.occludeTopY, maxOccludeY,
                    cs.isBuriedOccludable, (byte) FlatSurfacePalette.MAT_STONE, counts
                );
            } else {
                for (int i = 0; i < 4096; i++) {
                    counts[mat[secOff + i] & 0xFF]++;
                }
            }
            if (counts[FlatSurfacePalette.MAT_WATER] > 0) cs.secHasWater[si] = true;
            if (counts[FlatSurfacePalette.MAT_AIR] == 4096) {
                secBuf.writeBytes(airSectionBytes);
                continue;
            }
            FlatSectionEncoder.writeSectionBlocks(secBuf, mat, secOff, cs.globalIds, cs.isFluid, matCount, counts, cs.order, cs.remap);
            if (singleBiomeWire != null) {
                secBuf.writeBytes(singleBiomeWire);
            } else {
                secBuf.writeBytes(projectedBiomeBuf, projectedBiomeBuf.readerIndex(), projectedBiomeBuf.readableBytes());
            }
        }
    }
}
