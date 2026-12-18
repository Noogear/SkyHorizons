package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.nms.NmsWorldGen;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.List;
import java.util.Set;

/**
 * Bilinear 2.5D column fallback synthesizer for custom non-noise {@link ChunkGenerator}s,
 * sharing deep-ocean template fast-path, single-biome container reuse, and fault-isolated structure overlay.
 */
final class Column25DPipeline {
    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final NmsWorldGen.QuartBiomeLookup noiseBiomeSource;
    private final WorldTopology topology;
    private final SynthTemplates templates;
    private final SyntheticLighting lighting;
    private final PalettedContainerFactory containerFactory;
    private final Set<Biome> frozenBiomes;
    private final int minY;
    private final int maxY;
    private final int minSectionY;
    private final int sectionCount;
    private final int seaLevel;
    private final int heightBits;
    private volatile StructureIndex structureIndex;

    Column25DPipeline(
        ServerLevel level,
        ChunkFrameEncoder encoder,
        ChunkGenerator generator,
        RandomState randomState,
        NmsWorldGen.QuartBiomeLookup noiseBiomeSource,
        WorldTopology topology,
        SynthTemplates templates,
        SyntheticLighting lighting,
        StructureIndex structureIndex
    ) {
        this.level = level;
        this.encoder = encoder;
        this.generator = generator;
        this.randomState = randomState;
        this.noiseBiomeSource = noiseBiomeSource;
        this.topology = topology;
        this.templates = templates;
        this.lighting = lighting;
        this.containerFactory = level.palettedContainerFactory();
        this.frozenBiomes = topology.frozenBiomes();
        this.minY = topology.minY();
        this.maxY = minY + topology.worldHeight() - 1;
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.seaLevel = topology.seaLevel();
        this.heightBits = Mth.ceillog2(topology.worldHeight() + 1);
        this.structureIndex = structureIndex;
    }

    ChunkFrame synthesize(int cx, int cz) {
        if (noiseBiomeSource == null) return encoder.emptyFrame;
        SynthScratch sc = SynthScratch.POOL.get();
        StructureIndex si = structureIndex;
        List<StructureStart> affectingStarts = si != null ? safeQueryStructures(si, cx, cz) : List.of();

        int[] grid = sc.grid5x5;
        int baseX = cx << 4;
        int baseZ = cz << 4;
        int gridMax = Integer.MIN_VALUE;

        for (int gz = 0; gz < 5; gz++) {
            int wz = baseZ + (gz << 2);
            int row = gz * 5;
            for (int gx = 0; gx < 5; gx++) {
                int wx = baseX + (gx << 2);
                int h = generator.getBaseHeight(wx, wz, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
                int topY = Math.max(minY - 1, Math.min(maxY, h - 1));
                grid[row + gx] = topY;
                if (topY > gridMax) gridMax = topY;
            }
        }
        if (gridMax < minY && seaLevel <= minY && affectingStarts.isEmpty()) return encoder.emptyFrame;

        int surfQuartY = Math.max(minY, Math.min(maxY, Math.max(gridMax, seaLevel))) >> 2;
        boolean hasFrozenBiome = sc.sampleSurfaceBiomes(noiseBiomeSource, cx, cz, surfQuartY, frozenBiomes);
        Holder<Biome>[] biomes4x4 = sc.biomes4x4;
        Holder<Biome>[] uniqueBiomes = sc.uniqueBiomes;
        int uniqueCount = sc.uniqueBiomeCount;

        if (templates.hasDeepOceanTemplate() && gridMax <= seaLevel - SynthTemplates.DEEP_OCEAN_DEPTH
            && affectingStarts.isEmpty() && !hasFrozenBiome && uniqueCount > 0) {
            return templates.instantiateDeepOcean(cx, cz, biomes4x4, uniqueBiomes, uniqueCount);
        }

        int[] heights = sc.heights256;
        int[] surface = sc.surface;
        int minTerrainY = Integer.MAX_VALUE;
        int minSurfaceY = Integer.MAX_VALUE;
        int maxSurfaceY = Integer.MIN_VALUE;
        for (int cellZ = 0; cellZ < 4; cellZ++) {
            int r0 = cellZ * 5;
            int r1 = r0 + 5;
            for (int cellX = 0; cellX < 4; cellX++) {
                int h00 = grid[r0 + cellX], h10 = grid[r0 + cellX + 1];
                int h01 = grid[r1 + cellX], h11 = grid[r1 + cellX + 1];
                for (int dz = 0; dz < 4; dz++) {
                    int zRow = ((cellZ << 2) | dz) << 4;
                    int iz = 4 - dz;
                    for (int dx = 0; dx < 4; dx++) {
                        int ix = 4 - dx;
                        int topY = (h00 * ix * iz + h10 * dx * iz + h01 * ix * dz + h11 * dx * dz + 8) >> 4;
                        int col = zRow | ((cellX << 2) | dx);
                        heights[col] = topY;
                        int sy = Math.max(topY + 1, seaLevel);
                        surface[col] = sy;
                        if (topY < minTerrainY) minTerrainY = topY;
                        if (sy < minSurfaceY) minSurfaceY = sy;
                        if (sy > maxSurfaceY) maxSurfaceY = sy;
                    }
                }
            }
        }

        PalettedContainer<Holder<Biome>> sharedBiomes = uniqueCount == 1
            ? templates.singleBiomeContainerFor(uniqueBiomes[0])
            : templates.buildProjectedBiomeContainer(biomes4x4);

        int firstActiveSec = Math.max(0, (Math.max(minY, minTerrainY - 2) >> 4) - minSectionY);
        int lastActiveSec = Math.min(sectionCount - 1, (Math.max(maxSurfaceY - 1, minY) >> 4) - minSectionY);
        ChunkFrameEncoder.Snapshot snap = sc.borrowSnapshot(sectionCount);
        snap.fastSection = templates.solidStoneSection;
        snap.fastSectionBytes = templates.solidStoneBytes;
        for (int i = 0; i < firstActiveSec; i++) {
            snap.sections[i] = templates.solidStoneSection;
        }

        BlockState rock = topology.defaultBlock();
        BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        BlockState sand = Blocks.SAND.defaultBlockState();
        BlockState fluid = topology.defaultFluid();
        for (int siIdx = firstActiveSec; siIdx <= lastActiveSec; siIdx++) {
            int secBottom = (minSectionY + siIdx) << 4;
            int secTop = secBottom + 15;
            PalettedContainer<BlockState> blocks = containerFactory.createForBlockStates();
            for (int z = 0; z < 16; z++) {
                int zRow = z << 4;
                for (int x = 0; x < 16; x++) {
                    int topY = heights[zRow | x];
                    int fillTop = surface[zRow | x] - 1;
                    if (fillTop < secBottom) continue;
                    int yEnd = Math.min(secTop, fillTop);
                    for (int y = secBottom; y <= yEnd; y++) {
                        BlockState state = y > topY ? fluid
                            : (y == topY ? (topY < seaLevel - 1 ? sand : grass)
                            : (y >= topY - 2 ? (topY < seaLevel - 1 ? sand : dirt) : rock));
                        blocks.getAndSetUnchecked(x, y & 15, z, state);
                    }
                }
            }
            LevelChunkSection sec = new LevelChunkSection(blocks, sharedBiomes);
            sec.recalcBlockCounts();
            if (!sec.hasOnlyAir()) snap.sections[siIdx] = sec;
        }

        boolean placedStructures = false;
        if (!affectingStarts.isEmpty() && si != null) {
            long minMax = tryOverlayStructures(cx, cz, snap, sharedBiomes, affectingStarts, si, surface);
            if (minMax != Long.MIN_VALUE) {
                placedStructures = true;
                minSurfaceY = (int) (minMax >>> 32);
                maxSurfaceY = (int) minMax;
            }
        }
        snap.heights.put(Heightmap.Types.WORLD_SURFACE, sc.packHeightmapPooled(surface, minY, level.getHeight(), heightBits));
        if (topology.hasSky()) {
            lighting.fillSkyLight(snap, surface, minSurfaceY, maxSurfaceY, snap.sections, sc);
        }
        if (placedStructures) {
            lighting.fillBlockLight(cx, cz, snap, sc.lightQueue, sc);
        }
        return encoder.packSynthetic(cx, cz, snap);
    }

    private List<StructureStart> safeQueryStructures(StructureIndex si, int cx, int cz) {
        try {
            return si.queryAffecting(cx, cz);
        } catch (Throwable t) {
            if (t instanceof Error && !(t instanceof LinkageError || t instanceof AssertionError)) throw t;
            this.structureIndex = null;
            return List.of();
        }
    }

    private long tryOverlayStructures(
        int cx, int cz, ChunkFrameEncoder.Snapshot snap, PalettedContainer<Holder<Biome>> sharedBiomes,
        List<StructureStart> starts, StructureIndex si, int[] surface
    ) {
        try {
            ProtoChunk proto = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, level, containerFactory, null);
            LevelChunkSection[] protoSections = proto.getSections();
            for (int i = 0; i < sectionCount; i++) {
                LevelChunkSection existing = snap.sections[i];
                if (existing != null && existing != templates.solidStoneSection) {
                    protoSections[i] = existing;
                } else {
                    PalettedContainer<BlockState> blocks = existing == templates.solidStoneSection
                        ? new PalettedContainer<>(topology.defaultBlock(), containerFactory.blockStatesStrategy())
                        : containerFactory.createForBlockStates();
                    LevelChunkSection sec = new LevelChunkSection(blocks, sharedBiomes);
                    sec.recalcBlockCounts();
                    protoSections[i] = sec;
                }
            }
            if (!templates.overlayStructuresOnProto(proto, cx, cz, starts, si)) return Long.MIN_VALUE;
            SynthTemplates.copyNonEmptySections(protoSections, snap.sections, sectionCount);
            snap.fastSection = null;
            snap.fastSectionBytes = null;
            return SynthTemplates.extractSurfaceFromProto(proto, surface);
        } catch (Throwable t) {
            if (t instanceof Error && !(t instanceof LinkageError || t instanceof AssertionError)) throw t;
            this.structureIndex = null;
            return Long.MIN_VALUE;
        }
    }
}
