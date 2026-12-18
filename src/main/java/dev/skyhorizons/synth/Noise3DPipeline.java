package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.nms.AbstractStructureManager;
import dev.skyhorizons.nms.IsolatedGenWorld;
import dev.skyhorizons.nms.NmsWorldGen;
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

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.IntBinaryOperator;
import java.util.function.LongConsumer;

/**
 * 3D noise terrain synthesis pipeline orchestrating neighbor-coherent fast paths,
 * {@link BandPlanner}, {@link NmsWorldGen}, {@link StructureIndex}, {@link MacroFeatureDecorator},
 * and {@link ChunkFinalizer}.
 */
final class Noise3DPipeline {
    private static final int DEEP_OCEAN_DEPTH = SynthTemplates.DEEP_OCEAN_DEPTH;

    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final PalettedContainerFactory containerFactory;
    private final NoiseBasedChunkGenerator noiseGenerator;
    private final RandomState randomState;
    private final Registry<Biome> biomeRegistry;
    private final BiomeManager biomeManager;
    private final WorldGenerationContext genContext;
    private final StructureManager noOpStructures;
    private final NmsWorldGen.QuartBiomeLookup noiseBiomeSource;
    private final WorldTopology topology;
    private final SynthTemplates templates;
    private final ChunkBorderIndex borderIndex;
    private final UndergroundWavefront wavefront;
    private final StructureIndex structureIndex;
    private final MacroFeatureDecorator decorator;
    private final BandPlanner bandPlanner;
    private final ChunkFinalizer finalizer;
    private final LongConsumer onWavefrontUpgrade;
    private final IntBinaryOperator surfaceEstimator;
    private final Set<Biome> frozenBiomes;
    private final int minY;
    private final int minSectionY;
    private final int sectionCount;
    private final int seaLevel;

    Noise3DPipeline(
        ServerLevel level,
        ChunkFrameEncoder encoder,
        NoiseBasedChunkGenerator noiseGenerator,
        RandomState randomState,
        Registry<Biome> biomeRegistry,
        NmsWorldGen.QuartBiomeLookup noiseBiomeSource,
        WorldTopology topology,
        SynthTemplates templates,
        SyntheticLighting lighting,
        ChunkBorderIndex borderIndex,
        UndergroundWavefront wavefront,
        StructureIndex structureIndex,
        MacroFeatureDecorator decorator,
        LongConsumer onWavefrontUpgrade
    ) {
        this.level = level;
        this.encoder = encoder;
        this.containerFactory = level.palettedContainerFactory();
        this.noiseGenerator = noiseGenerator;
        this.randomState = randomState;
        this.biomeRegistry = biomeRegistry;
        this.biomeManager = level.getBiomeManager();
        this.genContext = new WorldGenerationContext(noiseGenerator, level, level);
        this.noOpStructures = AbstractStructureManager.noOp(level);
        this.noiseBiomeSource = noiseBiomeSource;
        this.topology = topology;
        this.templates = templates;
        this.borderIndex = borderIndex;
        this.wavefront = wavefront;
        this.structureIndex = structureIndex;
        this.decorator = decorator;
        this.bandPlanner = new BandPlanner(topology);
        this.finalizer = new ChunkFinalizer(level, topology, templates, lighting, borderIndex, wavefront, onWavefrontUpgrade);
        this.onWavefrontUpgrade = onWavefrontUpgrade;
        this.surfaceEstimator = !topology.hasCeiling() ? NmsWorldGen.resolveSurfaceEstimator(randomState) : null;
        this.frozenBiomes = topology.frozenBiomes();
        this.minY = topology.minY();
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.seaLevel = topology.seaLevel();
    }

    ChunkFrame synthesize(int cx, int cz) {
        SynthScratch sc = SynthScratch.POOL.get();
        prepare(cx, cz, sc);
        if (sc.fastVoid) {
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_VOID, null);
            return encoder.emptyFrame;
        }
        if (sc.fastDeepOcean) {
            Holder<Biome> dom = sc.uniqueBiomeCount == 1 ? sc.uniqueBiomes[0] : null;
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_DEEP_OCEAN, dom);
            return templates.instantiateDeepOcean(cx, cz, sc.biomes4x4, sc.uniqueBiomes, sc.uniqueBiomeCount);
        }
        ChunkFrameEncoder.Snapshot snap = synthesizeCore(cx, cz, sc);
        return snap == null ? encoder.emptyFrame : encoder.packSynthetic(cx, cz, snap);
    }

    private void prepare(int cx, int cz, SynthScratch sc) {
        List<StructureStart> affectingStarts = structureIndex != null ? structureIndex.queryAffecting(cx, cz) : List.of();
        sc.affectingStarts = affectingStarts;
        sc.ugHint = (!wavefront.isEmpty() && topology.supportsUndergroundHints()) ? wavefront.get(cx, cz) : null;
        sc.fastVoid = false;
        sc.fastDeepOcean = false;
        sc.uniqueBiomeCount = 0;

        boolean coherentVoid = topology.allowVoidFastPath() && affectingStarts.isEmpty()
            && borderIndex.hasCoherentVoidNeighbors(cx, cz);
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
            int bx = cx << 4;
            int bz = cz << 4;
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
            int bx = cx << 4;
            int bz = cz << 4;
            int hCenter = noiseGenerator.getBaseHeight(bx + 8, bz + 8, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
            if (hCenter <= minY) {
                int hCorner = noiseGenerator.getBaseHeight(bx + 2, bz + 2, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
                if (hCorner <= minY) {
                    sc.fastVoid = true;
                    return;
                }
            }
        }

        boolean deepOceanEligible = templates.hasDeepOceanTemplate() && sc.ugHint == null && hasEstimate
            && maxEst <= seaLevel - DEEP_OCEAN_DEPTH && affectingStarts.isEmpty();
        if (deepOceanEligible && noiseBiomeSource != null) {
            Holder<Biome> coherentOcean = borderIndex.coherentDeepOceanBiome(cx, cz);
            if (coherentOcean != null && !frozenBiomes.contains(coherentOcean.value())) {
                Holder<Biome> centerBiome = noiseBiomeSource.getNoiseBiome((cx << 2) + 2, seaLevel >> 2, (cz << 2) + 2);
                if (centerBiome == coherentOcean) {
                    sc.uniqueBiomes[0] = coherentOcean;
                    sc.uniqueBiomeCount = 1;
                    sc.fastDeepOcean = true;
                    return;
                }
            }
        }

        boolean hasFrozenBiome = !topology.hasCeiling() && noiseBiomeSource != null
            && sc.sampleSurfaceBiomes(noiseBiomeSource, cx, cz, Math.max(seaLevel, maxEst - 4) >> 2, frozenBiomes);
        sc.fastDeepOcean = deepOceanEligible && !hasFrozenBiome && sc.uniqueBiomeCount > 0;
    }

    private ChunkFrameEncoder.Snapshot synthesizeCore(int cx, int cz, SynthScratch sc) {
        BandPlanner.Plan plan = bandPlanner.plan(sc.hasEstimate, sc.minEst, sc.maxEst, sc.affectingStarts, sc.ugHint);
        List<StructureStart> affectingStarts = plan.mergedStarts();
        int uniqueCount = plan.ugMerged() ? 0 : sc.uniqueBiomeCount;

        StructureManager placeSm = affectingStarts.isEmpty() || structureIndex == null
            ? noOpStructures : structureIndex.managerFor(affectingStarts);
        StructureManager noiseSm = (placeSm == noOpStructures || !StructureIndex.needsBeardifier(affectingStarts))
            ? noOpStructures : placeSm;

        LevelHeightAccessor heightAccessor = plan.bandLimited()
            ? LevelHeightAccessor.create(plan.bandMinY(), plan.bandHeight()) : level;
        ChunkPos chunkPos = new ChunkPos(cx, cz);
        ProtoChunk proto;
        LevelChunkSection[] protoSections;
        if (uniqueCount >= 1) {
            PalettedContainer<Holder<Biome>> sharedBiomes = uniqueCount == 1
                ? templates.singleBiomeContainerFor(sc.uniqueBiomes[0])
                : templates.buildProjectedBiomeContainer(sc.biomes4x4);
            int secLen = heightAccessor.getSectionsCount();
            protoSections = new LevelChunkSection[secLen];
            for (int i = 0; i < secLen; i++) {
                protoSections[i] = new LevelChunkSection(containerFactory.createForBlockStates(), sharedBiomes);
            }
            proto = new ProtoChunk(chunkPos, UpgradeData.EMPTY, protoSections,
                new ProtoChunkTicks<>(), new ProtoChunkTicks<>(), heightAccessor, containerFactory, null);
        } else {
            proto = new ProtoChunk(chunkPos, UpgradeData.EMPTY, heightAccessor, containerFactory, null);
            protoSections = proto.getSections();
            noiseGenerator.createBiomes(randomState, Blender.empty(), noiseSm, proto).join();
            if (decorator != null) {
                uniqueCount = sc.collectUniqueBiomes(protoSections);
            }
        }
        proto.setPersistedStatus(ChunkStatus.BIOMES);

        if (!NmsWorldGen.runNoiseAndSurface(noiseGenerator, genContext, randomState, biomeManager, biomeRegistry, proto, noiseSm, cx, cz)) {
            return null;
        }

        boolean needStructures = !affectingStarts.isEmpty() && structureIndex != null;
        boolean needDecor = decorator != null && uniqueCount > 0;
        IsolatedGenWorld singleLevel = null;
        boolean primedHeightmaps = false;
        if (needStructures || needDecor) {
            singleLevel = new IsolatedGenWorld(
                level, proto, cx, cz, seaLevel, topology.belowBandFiller(), borderIndex::recordSpillover
            );
            if (needStructures) {
                structureIndex.placeStructures(proto, singleLevel, cx, cz, affectingStarts, placeSm);
            }
            if (needDecor) {
                primedHeightmaps = decorator.decorate(
                    proto, singleLevel, cx, cz, sc.uniqueBiomes, uniqueCount, topology.primeDecorHeightmaps()
                );
            }
        }

        return finalizer.finalizeChunk(
            cx, cz, plan, proto, protoSections, singleLevel, primedHeightmaps, uniqueCount, sc, this::synthesizeUndergroundBand
        );
    }

    private void synthesizeUndergroundBand(
        ChunkFrameEncoder.Snapshot snap,
        int cx, int cz,
        int ugMinY, int ugMaxY,
        int collapseBelowSec,
        UndergroundWavefront.Hint ugHint,
        SynthScratch sc
    ) {
        int maxUgSecExclusive = Math.min(sectionCount, collapseBelowSec - 1);
        int ugStartSec = (ugMinY >> 4) - minSectionY;
        if (ugStartSec >= maxUgSecExclusive) return;

        List<StructureStart> ugStarts = ugHint.starts();
        StructureManager ugPlaceSm = (!ugStarts.isEmpty() && structureIndex != null)
            ? structureIndex.managerFor(ugStarts) : noOpStructures;
        StructureManager ugNoiseSm = (ugPlaceSm == noOpStructures || !StructureIndex.needsBeardifier(ugStarts))
            ? noOpStructures : ugPlaceSm;
        LevelHeightAccessor ugAccessor = LevelHeightAccessor.create(ugMinY, ugMaxY - ugMinY);
        ProtoChunk ugProto = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, ugAccessor, containerFactory, null);
        noiseGenerator.createBiomes(randomState, Blender.empty(), ugNoiseSm, ugProto).join();
        ugProto.setPersistedStatus(ChunkStatus.BIOMES);

        if (!NmsWorldGen.runNoiseAndSurface(noiseGenerator, genContext, randomState, biomeManager, biomeRegistry, ugProto, ugNoiseSm, cx, cz)) {
            return;
        }

        LevelChunkSection[] ugSections = ugProto.getSections();
        int ugUniqueCount = decorator != null ? sc.collectUniqueBiomes(ugSections) : 0;

        boolean needUgStruct = !ugStarts.isEmpty() && structureIndex != null;
        boolean needUgDecor = decorator != null && ugUniqueCount > 0;
        if (needUgStruct || needUgDecor) {
            IsolatedGenWorld ugLevel = new IsolatedGenWorld(level, ugProto, cx, cz, seaLevel, topology.belowBandFiller(), null);
            if (needUgStruct) {
                structureIndex.placeStructures(ugProto, ugLevel, cx, cz, ugStarts, ugPlaceSm);
            }
            if (needUgDecor) {
                decorator.decorate(ugProto, ugLevel, cx, cz, sc.uniqueBiomes, ugUniqueCount, false);
            }
        }

        for (int i = 0; i < ugSections.length; i++) {
            int dst = ugStartSec + i;
            if (dst < 0 || dst >= maxUgSecExclusive) continue;
            LevelChunkSection s = ugSections[i];
            snap.sections[dst] = (s != null && !s.hasOnlyAir()) ? s : null;
        }

        wavefront.propagateFromSynthetic(
            cx, cz, ugHint, snap.sections, templates.solidStoneSection,
            minY, minSectionY, ugStartSec, maxUgSecExclusive, onWavefrontUpgrade
        );
    }
}
