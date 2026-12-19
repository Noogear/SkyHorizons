package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.nms.FlatSurfaceEngine;
import dev.skyhorizons.nms.IsolatedGenWorld;
import dev.skyhorizons.nms.MacroDensitySampler;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.ticks.ProtoChunkTicks;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntBinaryOperator;

/**
 * 3D noise terrain synthesis pipeline:
 * <ul>
 *   <li>Primary fast path (MC 26.3+ Overworld & End): 4x4 {@link MacroTileCache} + zero-{@code ProtoChunk}
 *       {@link FlatChunkCompiler} direct to wire.</li>
 *   <li>Fallback path (structures, complex {@code MaterialRule} biomes, Nether, MC 26.1): reuses cached
 *       {@link MacroTileCache} via {@link DensityRasterizer#rasterizeIntoProto} + {@code runSurfaceOnly}
 *       whenever no {@code Beardifier} is needed, running full noise + surface only when required.</li>
 * </ul>
 */
final class Noise3DPipeline {
    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final PalettedContainerFactory containerFactory;
    private final NoiseBasedChunkGenerator noiseGenerator;
    private final RandomState randomState;
    private final Registry<Biome> biomeRegistry;
    private final BiomeManager biomeManager;
    private final WorldGenerationContext genContext;
    private final StructureManager noOpStructures;
    private final NmsBridge.QuartBiomeLookup noiseBiomeSource;
    private final WorldTopology topology;
    private final SynthTemplates templates;
    private final ChunkBorderIndex borderIndex;
    private final IsolatedGenWorld.SpilloverSink spilloverSink;
    private final StructureIndex structureIndex;
    private final MacroFeatureDecorator decorator;
    private final BandPlanner bandPlanner;
    private final ChunkFinalizer finalizer;
    private final IntBinaryOperator surfaceEstimator;
    private final MacroTileCache macroTileCache;
    private final FlatChunkCompiler flatCompiler;
    private final int minY;
    private final int seaLevel;

    Noise3DPipeline(
        ServerLevel level,
        ChunkFrameEncoder encoder,
        NoiseBasedChunkGenerator noiseGenerator,
        RandomState randomState,
        Registry<Biome> biomeRegistry,
        NmsBridge.QuartBiomeLookup noiseBiomeSource,
        WorldTopology topology,
        SynthTemplates templates,
        SyntheticLighting lighting,
        ChunkBorderIndex borderIndex,
        StructureIndex structureIndex,
        MacroFeatureDecorator decorator
    ) {
        this.level = level;
        this.encoder = encoder;
        this.containerFactory = level.palettedContainerFactory();
        this.noiseGenerator = noiseGenerator;
        this.randomState = randomState;
        this.biomeRegistry = biomeRegistry;
        this.biomeManager = level.getBiomeManager();
        this.genContext = new WorldGenerationContext(noiseGenerator, level, level);
        this.noOpStructures = NmsBridge.INSTANCE.createNoOpStructureManager(level);
        this.noiseBiomeSource = noiseBiomeSource;
        this.topology = topology;
        this.templates = templates;
        this.borderIndex = borderIndex;
        this.spilloverSink = borderIndex::recordSpillover;
        this.structureIndex = structureIndex;
        this.decorator = decorator;
        this.bandPlanner = new BandPlanner(topology);
        this.finalizer = new ChunkFinalizer(level, topology, templates, lighting, borderIndex);
        this.surfaceEstimator = !topology.hasCeiling() ? NmsBridge.INSTANCE.resolveSurfaceEstimator(randomState) : null;
        MacroDensitySampler macroSampler = !topology.hasCeiling()
            ? NmsBridge.INSTANCE.createMacroDensitySampler(level, noiseGenerator, randomState, false)
            : null;
        this.macroTileCache = macroSampler != null ? new MacroTileCache(macroSampler, topology) : null;
        FlatSurfaceEngine surfaceEngine = macroTileCache != null
            ? NmsBridge.INSTANCE.createFlatSurfaceEngine(
                level, noiseGenerator, randomState, topology.minY(), topology.seaLevel(), topology.defaultBlock()
            )
            : null;
        this.flatCompiler = (macroTileCache != null && surfaceEngine != null)
            ? new FlatChunkCompiler(
                level, encoder, biomeRegistry, topology, templates, lighting, borderIndex, surfaceEngine, decorator
            )
            : null;
        this.minY = topology.minY();
        this.seaLevel = topology.seaLevel();
    }

    ChunkFrame synthesize(int cx, int cz) {
        SynthScratch sc = SynthScratch.POOL.get();
        try {
            ChunkFrame fast = tryFlatFastPath(cx, cz, sc);
            if (fast != null) return fast;
            prepareFallback(cx, cz, sc);
            if (sc.fastVoid) {
                if (macroTileCache == null) borderIndex.publishVoid(cx, cz);
                return encoder.emptyFrame;
            }
            ChunkFrameEncoder.Snapshot snap = synthesizeCore(cx, cz, sc);
            if (snap == null) return encoder.emptyFrame;
            return encoder.packSynthetic(cx, cz, snap);
        } finally {
            sc.clearNeighbors();
        }
    }

    /**
     * Shortest-branch primary path for MC 26.3+ non-ceiling dimensions (Overworld & End):
     * queries structures, fetches the shared 4x4 Macro-Tile, and compiles straight to wire with
     * zero neighbor shard locks and zero {@code ProtoChunk} allocation.
     */
    private ChunkFrame tryFlatFastPath(int cx, int cz, SynthScratch sc) {
        List<StructureStart> affectingStarts = structureIndex != null ? structureIndex.queryAffecting(cx, cz) : List.of();
        sc.affectingStarts = affectingStarts;
        sc.macroTile = null;
        sc.fastVoid = false;
        sc.uniqueBiomeCount = 0;

        if (flatCompiler != null && affectingStarts.isEmpty()) {
            MacroDensitySampler.TileData tile = macroTileCache.getOrComputeForChunk(cx, cz);
            sc.macroTile = tile;
            return flatCompiler.tryCompile(cx, cz, tile, sc);
        }
        return null;
    }

    private void prepareFallback(int cx, int cz, SynthScratch sc) {
        List<StructureStart> affectingStarts = sc.affectingStarts;

        // MC 26.3+ non-ceiling dimensions already get exact height bounds, void status, and 4x4 biomes
        // from the shared 4x4 Macro-Tile: skip heavy 4-shard-lock BorderSummary polling.
        if (macroTileCache != null) {
            borderIndex.probeLightNeighborsFast(level, cx, cz, sc);
            MacroDensitySampler.TileData tile = sc.macroTile;
            if (tile == null) {
                tile = macroTileCache.getOrComputeForChunk(cx, cz);
                sc.macroTile = tile;
            }
            int localIdx = MacroDensitySampler.TileData.chunkLocalIndex(cx, cz);
            if (tile.chunkMinEst != null && tile.chunkMaxEst != null) {
                sc.minEst = tile.chunkMinEst[localIdx];
                sc.maxEst = tile.chunkMaxEst[localIdx];
                sc.hasEstimate = true;
            } else {
                sc.minEst = seaLevel;
                sc.maxEst = seaLevel;
                sc.hasEstimate = false;
            }
            if (topology.allowVoidFastPath() && affectingStarts.isEmpty() && isTileChunkAllVoid(cx, cz, tile)) {
                sc.fastVoid = true;
                return;
            }
            populateBiomesFromTile(cx, cz, tile, sc);
            return;
        }

        borderIndex.probeNeighbors(level, topology, cx, cz, sc);

        boolean coherentVoid = topology.allowVoidFastPath() && affectingStarts.isEmpty() && sc.neighborVoidHits >= 2;
        if (coherentVoid) {
            int centerH = noiseGenerator.getBaseHeight((cx << 4) + 8, (cz << 4) + 8, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
            if (centerH <= minY) {
                sc.minEst = minY;
                sc.maxEst = minY;
                sc.hasEstimate = true;
                sc.fastVoid = true;
                return;
            }
        }

        int minEst = seaLevel;
        int maxEst = seaLevel;
        boolean hasEstimate = false;
        if (surfaceEstimator != null) {
            int bx = cx << 4, bz = cz << 4;
            int e0 = surfaceEstimator.applyAsInt(bx, bz);
            if (e0 != Integer.MIN_VALUE) {
                int e1 = surfaceEstimator.applyAsInt(bx + 15, bz);
                int e2 = surfaceEstimator.applyAsInt(bx, bz + 15);
                int e3 = surfaceEstimator.applyAsInt(bx + 15, bz + 15);
                int e4 = surfaceEstimator.applyAsInt(bx + 8, bz + 8);
                if (e1 != Integer.MIN_VALUE && e2 != Integer.MIN_VALUE && e3 != Integer.MIN_VALUE && e4 != Integer.MIN_VALUE) {
                    minEst = Math.min(Math.min(Math.min(e0, e1), Math.min(e2, e3)), e4);
                    maxEst = Math.max(Math.max(Math.max(e0, e1), Math.max(e2, e3)), e4);
                    hasEstimate = true;
                }
            }
        }
        sc.minEst = minEst;
        sc.maxEst = maxEst;
        sc.hasEstimate = hasEstimate;

        if (!coherentVoid && topology.allowVoidFastPath() && hasEstimate && maxEst <= minY && affectingStarts.isEmpty()) {
            int bx = cx << 4, bz = cz << 4;
            if (noiseGenerator.getBaseHeight(bx + 8, bz + 8, Heightmap.Types.WORLD_SURFACE_WG, level, randomState) <= minY
                && noiseGenerator.getBaseHeight(bx + 2, bz + 2, Heightmap.Types.WORLD_SURFACE_WG, level, randomState) <= minY) {
                sc.fastVoid = true;
                return;
            }
        }

        if (!topology.hasCeiling() && noiseBiomeSource != null) {
            sc.sampleSurfaceBiomes(noiseBiomeSource, cx, cz, Math.max(seaLevel, maxEst - 4) >> 2, sc.neighborUniformBiome);
        }
    }

    private static void populateBiomesFromTile(int cx, int cz, MacroDensitySampler.TileData tile, SynthScratch sc) {
        if (tile.isUniformBiome()) {
            Holder<Biome> sole = tile.biomePalette[0];
            Arrays.fill(sc.biomes4x4, sole);
            sc.uniqueBiomes[0] = sole;
            sc.uniqueBiomeCount = 1;
            return;
        }
        int qBaseX = (cx & 3) << 2, qBaseZ = (cz & 3) << 2;
        int uniqueCount = 0;
        for (int qz = 0; qz < 4; qz++) {
            int row = qz << 2, tRow = (qBaseZ + qz) << 4;
            for (int qx = 0; qx < 4; qx++) {
                Holder<Biome> h = tile.biomePalette[tile.biomes16x16[tRow | (qBaseX + qx)] & 0xFF];
                sc.biomes4x4[row | qx] = h;
                boolean seen = false;
                for (int u = 0; u < uniqueCount; u++) {
                    if (sc.uniqueBiomes[u] == h) { seen = true; break; }
                }
                if (!seen) sc.uniqueBiomes[uniqueCount++] = h;
            }
        }
        sc.uniqueBiomeCount = uniqueCount;
    }

    private static boolean isTileChunkAllVoid(int cx, int cz, MacroDensitySampler.TileData tile) {
        int cellsXz = 16 / tile.cellSizeXz;
        int baseIx = (cx & 3) * cellsXz, baseIz = (cz & 3) * cellsXz;
        int sizeX = tile.sizeX, sizeY = tile.sizeY;
        float[] coarse = tile.coarseDensity;
        for (int iz = baseIz, zEnd = baseIz + cellsXz; iz <= zEnd; iz++) {
            int zRow = iz * sizeX;
            for (int ix = baseIx, xEnd = baseIx + cellsXz; ix <= xEnd; ix++) {
                int colOff = (zRow + ix) * sizeY;
                for (int iy = 0; iy < sizeY; iy++) {
                    if (coarse[colOff + iy] > 0.0F) return false;
                }
            }
        }
        return true;
    }

    private ChunkFrameEncoder.Snapshot synthesizeCore(int cx, int cz, SynthScratch sc) {
        BandPlanner.Plan plan = bandPlanner.plan(sc);
        List<StructureStart> affectingStarts = sc.affectingStarts;
        int projectedBiomes = sc.uniqueBiomeCount;
        int uniqueCount = projectedBiomes;

        StructureManager placeSm = affectingStarts.isEmpty() || structureIndex == null
            ? noOpStructures : structureIndex.managerFor(affectingStarts);
        StructureManager noiseSm = (placeSm == noOpStructures || !StructureIndex.needsBeardifier(affectingStarts))
            ? noOpStructures : placeSm;

        ChunkPos chunkPos = new ChunkPos(cx, cz);
        ProtoChunk proto = createProtoChunk(chunkPos, plan, noiseSm, projectedBiomes, sc);
        LevelChunkSection[] protoSections = proto.getSections();
        if (uniqueCount < 1) {
            uniqueCount = sc.collectUniqueBiomes(protoSections);
        }
        Set<Holder<Biome>> possibleBiomes = buildBiomeSet(sc.uniqueBiomes, uniqueCount);

        MacroDensitySampler.TileData tile = sc.macroTile;
        boolean reusedTileDensity = false;
        if (tile != null && noiseSm == noOpStructures
            && !tile.hitCeiling(MacroDensitySampler.TileData.chunkLocalIndex(cx, cz))
            && plan.bandMinY() >= tile.bandMinY
            && (plan.bandMinY() + plan.bandHeight()) <= tile.bandMaxY) {
            DensityRasterizer.rasterizeIntoProto(
                cx, cz, tile, proto, containerFactory, topology.defaultBlock(), topology.defaultFluid(), seaLevel
            );
            reusedTileDensity = NmsBridge.INSTANCE.runSurfaceOnly(
                level, noiseGenerator, randomState, biomeManager, proto, noiseSm, cx, cz, possibleBiomes
            );
        }

        if (!reusedTileDensity) {
            if (!NmsBridge.INSTANCE.runNoiseAndSurface(
                level, noiseGenerator, genContext, randomState, biomeManager, biomeRegistry, proto, noiseSm, cx, cz, possibleBiomes
            )) {
                return null;
            }
            for (int step = 0; step < 2 && plan.bandLimited()
                && plan.bandMinY() + plan.bandHeight() < topology.activeTopY()
                && hasNonAirTopLayer(protoSections[protoSections.length - 1]); step++) {
                int nextTop = step == 0
                    ? Math.min(topology.activeTopY(), plan.bandMinY() + plan.bandHeight() + 48)
                    : topology.activeTopY();
                plan = new BandPlanner.Plan(
                    plan.bandMinY(), nextTop - plan.bandMinY(),
                    plan.bandMinY() > minY || nextTop < minY + topology.worldHeight()
                );
                proto = createProtoChunk(chunkPos, plan, noiseSm, projectedBiomes, sc);
                protoSections = proto.getSections();
                if (projectedBiomes < 1) {
                    uniqueCount = sc.collectUniqueBiomes(protoSections);
                    possibleBiomes = buildBiomeSet(sc.uniqueBiomes, uniqueCount);
                }
                if (!NmsBridge.INSTANCE.runNoiseAndSurface(
                    level, noiseGenerator, genContext, randomState, biomeManager, biomeRegistry, proto, noiseSm, cx, cz, possibleBiomes
                )) {
                    return null;
                }
            }
        }

        boolean needStructures = !affectingStarts.isEmpty() && structureIndex != null;
        boolean needDecor = decorator != null && uniqueCount > 0 && decorator.hasFeatures(sc.uniqueBiomes, uniqueCount);
        IsolatedGenWorld singleLevel = null;
        boolean primedHeightmaps = false;
        if (needStructures || needDecor) {
            singleLevel = sc.borrowGenWorld(
                level, proto, cx, cz, seaLevel, topology.belowBandFiller(), spilloverSink
            );
            if (needStructures) {
                structureIndex.placeStructures(proto, singleLevel, cx, cz, affectingStarts, placeSm);
            }
            if (needDecor) {
                primedHeightmaps = decorator.decorate(
                    proto, singleLevel, cx, cz, sc, uniqueCount, topology.primeDecorHeightmaps()
                );
            }
        }

        return finalizer.finalizeChunk(
            cx, cz, plan, proto, protoSections, singleLevel, primedHeightmaps, uniqueCount, macroTileCache == null, sc
        );
    }

    private ProtoChunk createProtoChunk(
        ChunkPos chunkPos, BandPlanner.Plan plan, StructureManager noiseSm, int uniqueCount, SynthScratch sc
    ) {
        LevelHeightAccessor heightAccessor = plan.bandLimited()
            ? LevelHeightAccessor.create(plan.bandMinY(), plan.bandHeight()) : level;
        ProtoChunk proto;
        if (uniqueCount >= 1) {
            PalettedContainer<Holder<Biome>> sharedBiomes = uniqueCount == 1
                ? templates.singleBiomeContainerFor(sc.uniqueBiomes[0])
                : templates.buildProjectedBiomeContainer(sc.biomes4x4);
            int secLen = heightAccessor.getSectionsCount();
            LevelChunkSection[] sections = new LevelChunkSection[secLen];
            for (int i = 0; i < secLen; i++) {
                sections[i] = new LevelChunkSection(containerFactory.createForBlockStates(), sharedBiomes);
            }
            proto = new ProtoChunk(chunkPos, UpgradeData.EMPTY, sections,
                new ProtoChunkTicks<>(), new ProtoChunkTicks<>(), heightAccessor, containerFactory, null);
        } else {
            proto = new ProtoChunk(chunkPos, UpgradeData.EMPTY, heightAccessor, containerFactory, null);
            noiseGenerator.createBiomes(randomState, Blender.empty(), noiseSm, proto).join();
        }
        proto.setPersistedStatus(ChunkStatus.BIOMES);
        return proto;
    }

    private static Set<Holder<Biome>> buildBiomeSet(Holder<Biome>[] uniqueBiomes, int count) {
        if (count <= 0) return null;
        if (count == 1) return Set.of(uniqueBiomes[0]);
        HashSet<Holder<Biome>> set = new HashSet<>(count * 2);
        for (int i = 0; i < count; i++) set.add(uniqueBiomes[i]);
        return set;
    }

    private static boolean hasNonAirTopLayer(LevelChunkSection topSec) {
        if (topSec == null || topSec.hasOnlyAir()) return false;
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                if (!topSec.getBlockState(lx, 15, lz).isAir()) return true;
            }
        }
        return false;
    }
}
