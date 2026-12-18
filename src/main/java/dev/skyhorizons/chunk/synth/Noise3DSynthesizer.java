package dev.skyhorizons.chunk.synth;

import dev.skyhorizons.chunk.ChunkFrame;
import dev.skyhorizons.chunk.SkyChunkEncoder;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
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
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.ticks.ProtoChunkTicks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.IntBinaryOperator;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/**
 * 3D noise terrain, surface rule, structure/feature, dual-band cavern, and self-verifying
 * solid-floor sealing synthesizer for {@link NoiseBasedChunkGenerator} dimensions.
 */
final class Noise3DSynthesizer {
    private static final Predicate<BlockState> IS_AIR = BlockState::isAir;
    private static final int DEEP_OCEAN_DEPTH = SynthTemplates.DEEP_OCEAN_DEPTH;

    private final ServerLevel level;
    private final SkyChunkEncoder encoder;
    private final PalettedContainerFactory containerFactory;
    private final NoiseBasedChunkGenerator noiseGenerator;
    private final RandomState randomState;
    private final Registry<Biome> biomeRegistry;
    private final BiomeManager biomeManager;
    private final WorldGenerationContext genContext;
    private final SynthNmsAdapter.NoOpStructureManager noOpStructures;
    private final SynthNmsAdapter.QuartBiomeLookup noiseBiomeSource;
    private final WorldModel model;
    private final SynthTemplates templates;
    private final SyntheticLighting lighting;
    private final ChunkBorderIndex borderIndex;
    private final UndergroundPortalIndex undergroundHints;
    private final StructureIndex structureCache;
    private final SurfaceFeatureDecorator vanillaDecorator;
    private final LongConsumer onUndergroundWavefrontUpgrade;
    private final IntBinaryOperator surfaceEstimator;
    private final Set<Biome> frozenBiomes;
    private final LevelChunkSection solidStoneSection;
    private final byte[] solidStoneBytes;
    private final int minY;
    private final int maxY;
    private final int minSectionY;
    private final int sectionCount;
    private final int seaLevel;
    private final int heightBits;

    Noise3DSynthesizer(
        ServerLevel level,
        SkyChunkEncoder encoder,
        NoiseBasedChunkGenerator noiseGenerator,
        RandomState randomState,
        Registry<Biome> biomeRegistry,
        SynthNmsAdapter.QuartBiomeLookup noiseBiomeSource,
        WorldModel model,
        SynthTemplates templates,
        SyntheticLighting lighting,
        ChunkBorderIndex borderIndex,
        UndergroundPortalIndex undergroundHints,
        StructureIndex structureCache,
        SurfaceFeatureDecorator vanillaDecorator,
        LongConsumer onUndergroundWavefrontUpgrade
    ) {
        this.level = level;
        this.encoder = encoder;
        this.containerFactory = level.palettedContainerFactory();
        this.noiseGenerator = noiseGenerator;
        this.randomState = randomState;
        this.biomeRegistry = biomeRegistry;
        this.biomeManager = level.getBiomeManager();
        this.genContext = new WorldGenerationContext(noiseGenerator, level, level);
        this.noOpStructures = new SynthNmsAdapter.NoOpStructureManager(level);
        this.noiseBiomeSource = noiseBiomeSource;
        this.model = model;
        this.templates = templates;
        this.lighting = lighting;
        this.borderIndex = borderIndex;
        this.undergroundHints = undergroundHints;
        this.structureCache = structureCache;
        this.vanillaDecorator = vanillaDecorator;
        this.onUndergroundWavefrontUpgrade = onUndergroundWavefrontUpgrade;
        this.surfaceEstimator = !model.hasCeiling() ? SynthNmsAdapter.resolveSurfaceEstimator(randomState) : null;
        this.frozenBiomes = buildFrozenBiomeSet(biomeRegistry);
        this.solidStoneSection = templates.solidStoneSection;
        this.solidStoneBytes = templates.solidStoneBytes;
        this.minY = model.minY();
        this.maxY = minY + model.worldHeight() - 1;
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.seaLevel = model.seaLevel();
        this.heightBits = Mth.ceillog2(model.worldHeight() + 1);
    }

    private static Set<Biome> buildFrozenBiomeSet(Registry<Biome> registry) {
        Set<Biome> set = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var entry : registry.entrySet()) {
            if (entry.getKey().identifier().getPath().contains("frozen")) {
                set.add(entry.getValue());
            }
        }
        return set;
    }

    private void prepareNoise3D(int cx, int cz, ChunkSynthesizer.Scratch sc) {
        List<StructureStart> affectingStarts = structureCache != null ? structureCache.queryAffecting(cx, cz) : List.of();
        sc.affectingStarts = affectingStarts;
        sc.ugHint = (model.supportsUndergroundHints() && undergroundHints != null && !undergroundHints.isEmpty())
            ? undergroundHints.get(cx, cz) : null;
        sc.voidChunk = false;
        sc.deepOcean = false;
        sc.uniqueCount = 0;

        // Neighbor-coherent void fast path: if >= 2 cardinal neighbors are void and no structures touch this chunk,
        // verify with a single center column check and skip both 5-point estimation and 3D noise.
        boolean coherentVoid = model.allowVoidFastPath() && affectingStarts.isEmpty()
            && borderIndex.hasCoherentVoidNeighbors(cx, cz);
        if (coherentVoid) {
            int centerH = noiseGenerator.getBaseHeight((cx << 4) + 8, (cz << 4) + 8, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
            if (centerH <= minY) {
                sc.minEst = minY;
                sc.maxEst = minY;
                sc.hasEstimate = true;
                sc.voidChunk = true;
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

        // Topology-driven void fast path for void-bottom dimensions (End, skyblock, floating island gaps).
        if (!coherentVoid && model.allowVoidFastPath() && hasEstimate && maxEst <= minY && affectingStarts.isEmpty()) {
            int bx = cx << 4;
            int bz = cz << 4;
            int hCenter = noiseGenerator.getBaseHeight(bx + 8, bz + 8, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
            if (hCenter <= minY) {
                int hCorner = noiseGenerator.getBaseHeight(bx + 2, bz + 2, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
                if (hCorner <= minY) {
                    sc.voidChunk = true;
                    return;
                }
            }
        }

        // Neighbor-coherent deep-ocean fast path: if >= 2 cardinal neighbors share a single deep-ocean biome,
        // verify with 1 center climate sample instead of 16.
        boolean deepOceanEligible = model.allowDeepFluidTemplate() && sc.ugHint == null && hasEstimate
            && maxEst <= seaLevel - DEEP_OCEAN_DEPTH && affectingStarts.isEmpty() && templates.hasDeepOceanTemplate();
        if (deepOceanEligible && noiseBiomeSource != null) {
            Holder<Biome> coherentOcean = borderIndex.coherentDeepOceanBiome(cx, cz);
            if (coherentOcean != null && !frozenBiomes.contains(coherentOcean.value())) {
                Holder<Biome> centerBiome = noiseBiomeSource.getNoiseBiome((cx << 2) + 2, seaLevel >> 2, (cz << 2) + 2);
                if (centerBiome == coherentOcean) {
                    sc.uniqueBiomes[0] = coherentOcean;
                    sc.uniqueCount = 1;
                    sc.deepOcean = true;
                    return;
                }
            }
        }

        // 2D-projected 4x4 surface biomes (16 climate samples, zero heap allocations).
        // Biased toward maxEst - 4 so steep snowy peaks sample summit biomes instead of mid-slope meadows.
        boolean hasFrozenBiome = false;
        int uniqueCount = 0;
        if (!model.hasCeiling() && noiseBiomeSource != null) {
            int surfQuartY = Math.max(seaLevel, maxEst - 4) >> 2;
            int qxBase = cx << 2;
            int qzBase = cz << 2;
            Holder<Biome>[] biomes4x4 = sc.biomes4x4;
            Holder<Biome>[] uniqueBiomes = sc.uniqueBiomes;
            for (int qz = 0; qz < 4; qz++) {
                int row = qz << 2;
                for (int qx = 0; qx < 4; qx++) {
                    Holder<Biome> holder = noiseBiomeSource.getNoiseBiome(qxBase + qx, surfQuartY, qzBase + qz);
                    biomes4x4[row | qx] = holder;
                    boolean seen = false;
                    for (int u = 0; u < uniqueCount; u++) {
                        if (uniqueBiomes[u] == holder) {
                            seen = true;
                            break;
                        }
                    }
                    if (!seen) {
                        uniqueBiomes[uniqueCount++] = holder;
                        if (!hasFrozenBiome && frozenBiomes.contains(holder.value())) {
                            hasFrozenBiome = true;
                        }
                    }
                }
            }
        }
        sc.uniqueCount = uniqueCount;
        sc.deepOcean = deepOceanEligible && !hasFrozenBiome && uniqueCount > 0;
    }

    ChunkFrame synthesize(int cx, int cz) {
        ChunkSynthesizer.Scratch sc = ChunkSynthesizer.Scratch.THREAD_LOCAL.get();
        prepareNoise3D(cx, cz, sc);
        if (sc.voidChunk) {
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_VOID, null);
            return encoder.empty;
        }
        if (sc.deepOcean) {
            Holder<Biome> dom = sc.uniqueCount == 1 ? sc.uniqueBiomes[0] : null;
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_DEEP_OCEAN, dom);
            return templates.instantiateDeepOcean(cx, cz, sc.biomes4x4, sc.uniqueBiomes, sc.uniqueCount);
        }
        SkyChunkEncoder.Snapshot snap = synthesizeNoise3DCore(cx, cz, sc);
        return snap == null ? encoder.empty : encoder.packSynthetic(cx, cz, snap);
    }

    @SuppressWarnings("unchecked")
    private SkyChunkEncoder.Snapshot synthesizeNoise3DCore(int cx, int cz, ChunkSynthesizer.Scratch sc) {
        List<StructureStart> affectingStarts = sc.affectingStarts;
        UndergroundPortalIndex.Hint ugHint = sc.ugHint;
        Holder<Biome>[] biomes4x4 = sc.biomes4x4;
        Holder<Biome>[] uniqueBiomes = sc.uniqueBiomes;
        int uniqueCount = sc.uniqueCount;

        StructureManager placeSm = (affectingStarts.isEmpty() || structureCache == null) ? noOpStructures : structureCache.managerFor(affectingStarts);
        StructureManager noiseSm = (placeSm == noOpStructures || !StructureIndex.needsBeardifier(affectingStarts)) ? noOpStructures : placeSm;
        int worldHeight = model.worldHeight();
        int worldTop = minY + worldHeight;
        int bandMinY = minY;
        int bandHeight = worldHeight;
        boolean bandLimited = false;

        // Tight 3D noise vertical band around terrain; when high-altitude floating islands are detected
        // (WorldModel.hasHighAltitudeTerrain), keep the upper bound at activeTopY so skylands are never clipped.
        if (model.supportsSurfaceBand() && sc.hasEstimate) {
            int bMinEst = sc.minEst;
            int bMaxEst = sc.maxEst;
            for (int i = 0, n = affectingStarts.size(); i < n; i++) {
                BoundingBox bb = affectingStarts.get(i).getBoundingBox();
                if (bb.minY() < bMinEst) bMinEst = bb.minY();
                if (bb.maxY() > bMaxEst) bMaxEst = bb.maxY();
            }
            int bMin = Math.max(minY, ((Math.min(bMinEst - 16, seaLevel - 16)) >> 4) << 4);
            int bMax = model.hasHighAltitudeTerrain()
                ? model.activeTopY()
                : Math.min(worldTop, (((Math.max(bMaxEst + 16, seaLevel + 16)) + 15) >> 4) << 4);
            if (bMax - bMin < 32) {
                bMax = Math.min(worldTop, bMin + 32);
                bMin = Math.max(minY, bMax - 32);
            }
            if (bMin > minY || bMax < worldTop) {
                bandMinY = bMin;
                bandHeight = bMax - bMin;
                bandLimited = true;
            }
        } else if (model.activeTopY() < worldTop) {
            bandMinY = minY;
            bandHeight = model.activeTopY() - minY;
            bandLimited = true;
        }

        // L2 Dual-Band Underground Penetration: either merge into the surface band (when within 1 section)
        // or synthesize a separate lower band beneath an airtight >=16-block solidStoneSection barrier.
        boolean dualBandDisjoint = false;
        boolean ugMerged = false;
        int ugMinY = 0;
        int ugMaxY = 0;
        if (model.supportsUndergroundHints() && ugHint != null) {
            ugMinY = Math.max(minY, (ugHint.minY() >> 4) << 4);
            ugMaxY = Math.min(worldTop, ((ugHint.maxY() + 15) >> 4) << 4);
            if (ugMaxY - ugMinY < 32) {
                ugMaxY = Math.min(worldTop, ugMinY + 32);
                ugMinY = Math.max(minY, ugMaxY - 32);
            }
            if (!bandLimited || ugMaxY + 16 >= bandMinY) {
                int mergedMin = Math.min(bandMinY, ugMinY);
                int mergedMax = Math.max(bandMinY + bandHeight, ugMaxY);
                bandMinY = mergedMin;
                bandHeight = mergedMax - mergedMin;
                bandLimited = (bandMinY > minY || mergedMax < worldTop);
                if (!ugHint.starts().isEmpty()) {
                    if (affectingStarts.isEmpty()) {
                        affectingStarts = ugHint.starts();
                    } else {
                        ArrayList<StructureStart> combined = new ArrayList<>(affectingStarts.size() + ugHint.starts().size());
                        combined.addAll(affectingStarts);
                        for (StructureStart s : ugHint.starts()) {
                            if (!combined.contains(s)) combined.add(s);
                        }
                        affectingStarts = combined;
                    }
                    placeSm = structureCache != null ? structureCache.managerFor(affectingStarts) : noOpStructures;
                    noiseSm = (placeSm == noOpStructures || !StructureIndex.needsBeardifier(affectingStarts)) ? noOpStructures : placeSm;
                }
                uniqueCount = 0;
                ugMerged = true;
            } else {
                dualBandDisjoint = true;
            }
        }

        LevelHeightAccessor heightAccessor = bandLimited ? LevelHeightAccessor.create(bandMinY, bandHeight) : level;
        ChunkPos chunkPos = new ChunkPos(cx, cz);
        ProtoChunk proto;
        LevelChunkSection[] protoSections;
        if (uniqueCount >= 1) {
            PalettedContainer<Holder<Biome>> sharedBiomes = uniqueCount == 1
                ? templates.singleBiomeContainerFor(uniqueBiomes[0])
                : templates.buildProjectedBiomeContainer(biomes4x4);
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
            if (vanillaDecorator != null) {
                uniqueCount = sc.collectUniqueBiomes(protoSections);
            }
        }
        proto.setPersistedStatus(ChunkStatus.BIOMES);

        if (!SynthNmsAdapter.runNoiseAndSurface(noiseGenerator, genContext, randomState, biomeManager, biomeRegistry, proto, noiseSm, cx, cz)) {
            return null;
        }

        boolean needStructures = !affectingStarts.isEmpty() && structureCache != null;
        boolean needDecor = vanillaDecorator != null && uniqueCount > 0;
        IsolatedChunkGenLevel singleLevel = null;
        boolean primedHeightmaps = false;
        if (needStructures || needDecor) {
            singleLevel = new IsolatedChunkGenLevel(level, proto, cx, cz, seaLevel, model.belowBandFiller(), borderIndex);
            if (needStructures) {
                structureCache.placeStructures(proto, singleLevel, cx, cz, affectingStarts, placeSm);
            }
            if (needDecor) {
                primedHeightmaps = vanillaDecorator.decorate(
                    proto, singleLevel, cx, cz, uniqueBiomes, uniqueCount, model.primeDecorHeightmaps());
            }
        }

        int bandStartSec = (bandMinY >> 4) - minSectionY;
        int bandEndSec = bandStartSec + protoSections.length;
        LevelChunkSection[] extraTop = singleLevel != null ? singleLevel.extraTopSections() : null;
        int extraTopStartSec = singleLevel != null ? singleLevel.extraTopStartSectionY() : 0;
        int highestExtra = singleLevel != null ? singleLevel.highestExtraIndex() : -1;

        boolean[] secHasAir = sc.secHasAir;
        if (protoSections.length > secHasAir.length) {
            secHasAir = new boolean[protoSections.length];
        }
        int[] surface = sc.surface256;
        int minSurfaceY = Integer.MAX_VALUE;
        int maxSurfaceY = Integer.MIN_VALUE;
        boolean anyNonAir = false;

        if (primedHeightmaps) {
            if (extraTop == null || highestExtra < 0) {
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    for (int x = 0; x < 16; x++) {
                        int h = proto.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                        int sy;
                        if (h >= bandMinY) {
                            sy = h + 1;
                            anyNonAir = true;
                        } else {
                            sy = bandMinY;
                        }
                        surface[row | x] = sy;
                        if (sy < minSurfaceY) minSurfaceY = sy;
                        if (sy > maxSurfaceY) maxSurfaceY = sy;
                    }
                }
            } else {
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    for (int x = 0; x < 16; x++) {
                        int foundY = -1;
                        for (int ei = highestExtra; ei >= 0; ei--) {
                            LevelChunkSection sec = extraTop[ei];
                            if (sec == null || sec.hasOnlyAir()) continue;
                            int secBaseY = (extraTopStartSec + ei) << 4;
                            for (int ly = 15; ly >= 0; ly--) {
                                if (!sec.getBlockState(x, ly, z).isAir()) {
                                    foundY = secBaseY + ly + 1;
                                    break;
                                }
                            }
                            if (foundY >= 0) break;
                        }
                        int sy;
                        if (foundY >= 0) {
                            sy = foundY;
                            anyNonAir = true;
                        } else {
                            int h = proto.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                            if (h >= bandMinY) {
                                sy = h + 1;
                                anyNonAir = true;
                            } else {
                                sy = bandMinY;
                            }
                        }
                        surface[row | x] = sy;
                        if (sy < minSurfaceY) minSurfaceY = sy;
                        if (sy > maxSurfaceY) maxSurfaceY = sy;
                    }
                }
            }
        } else {
            int highestNonAirIdx = -1;
            for (int si = 0; si < protoSections.length; si++) {
                LevelChunkSection sec = protoSections[si];
                boolean onlyAir = sec == null || sec.hasOnlyAir();
                if (!onlyAir) highestNonAirIdx = si;
                secHasAir[si] = onlyAir || sec.getStates().maybeHas(IS_AIR);
            }
            if (highestNonAirIdx < 0 && highestExtra < 0 && bandStartSec == 0) {
                borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_VOID, null);
                return null;
            }
            for (int z = 0; z < 16; z++) {
                int row = z << 4;
                for (int x = 0; x < 16; x++) {
                    int sy = bandMinY;
                    int foundY = -1;
                    if (extraTop != null && highestExtra >= 0) {
                        for (int ei = highestExtra; ei >= 0; ei--) {
                            LevelChunkSection sec = extraTop[ei];
                            if (sec == null || sec.hasOnlyAir()) continue;
                            int secBaseY = (extraTopStartSec + ei) << 4;
                            for (int ly = 15; ly >= 0; ly--) {
                                if (!sec.getBlockState(x, ly, z).isAir()) {
                                    foundY = secBaseY + ly + 1;
                                    anyNonAir = true;
                                    break;
                                }
                            }
                            if (foundY >= 0) break;
                        }
                    }
                    if (foundY < 0) {
                        for (int si = highestNonAirIdx; si >= 0; si--) {
                            LevelChunkSection sec = protoSections[si];
                            if (sec == null || sec.hasOnlyAir()) continue;
                            int secBaseY = bandMinY + (si << 4);
                            if (!secHasAir[si]) {
                                foundY = secBaseY + 16;
                                anyNonAir = true;
                                break;
                            }
                            for (int ly = 15; ly >= 0; ly--) {
                                if (!sec.getBlockState(x, ly, z).isAir()) {
                                    foundY = secBaseY + ly + 1;
                                    anyNonAir = true;
                                    break;
                                }
                            }
                            if (foundY >= 0) break;
                        }
                    }
                    if (foundY >= 0) sy = foundY;
                    surface[row | x] = sy;
                    if (sy < minSurfaceY) minSurfaceY = sy;
                    if (sy > maxSurfaceY) maxSurfaceY = sy;
                }
            }
        }
        if (!anyNonAir && bandStartSec == 0) {
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_VOID, null);
            return null;
        }

        // Self-verifying solid-floor sealing: scan downward from (minSurfaceY - 2) to find an actually
        // air-free solid rock section before collapsing lower sections. Prevents floating islands,
        // natural arches, and hybrid skylands from being filled underneath with stone pillars.
        int collapseBelowSec = bandStartSec;
        if (!ugMerged && model.hasSky() && solidStoneSection != null && minSurfaceY > minY + 18) {
            int candidate = Math.min(bandEndSec - 1, ((minSurfaceY - 2) >> 4) - minSectionY);
            int verified = -1;
            for (int s = candidate; s >= bandStartSec; s--) {
                int pi = s - bandStartSec;
                if (pi >= 0 && pi < protoSections.length) {
                    boolean hasAir;
                    if (primedHeightmaps) {
                        LevelChunkSection psec = protoSections[pi];
                        hasAir = psec == null || psec.hasOnlyAir() || psec.getStates().maybeHas(IS_AIR);
                    } else {
                        hasAir = secHasAir[pi];
                    }
                    if (!hasAir) {
                        verified = s;
                        break;
                    }
                }
            }
            if (verified >= bandStartSec) {
                collapseBelowSec = verified;
            } else if (!model.hasSolidFloor()) {
                collapseBelowSec = 0;
            }
        }

        SkyChunkEncoder.Snapshot snap = sc.borrowSnapshot(sectionCount);
        snap.fastSection = solidStoneSection;
        snap.fastSectionBytes = solidStoneBytes;
        for (int i = 0; i < sectionCount; i++) {
            if (i < collapseBelowSec) {
                snap.sections[i] = solidStoneSection;
            } else if (i >= bandStartSec && i < bandEndSec) {
                LevelChunkSection s = protoSections[i - bandStartSec];
                if (s != null && !s.hasOnlyAir()) {
                    snap.sections[i] = s;
                }
            }
        }
        if (extraTop != null && highestExtra >= 0) {
            int baseIdx = extraTopStartSec - minSectionY;
            for (int ei = 0; ei <= highestExtra; ei++) {
                LevelChunkSection s = extraTop[ei];
                if (s != null && !s.hasOnlyAir()) {
                    int dst = baseIdx + ei;
                    if (dst >= 0 && dst < sectionCount) {
                        snap.sections[dst] = s;
                    }
                }
            }
        }

        Holder<Biome> domBiome = uniqueCount > 0 ? uniqueBiomes[0] : model.fallbackBiome();

        // Stitch pending cross-chunk neighbor spillover blocks (tree canopies, structure eaves) into air slots.
        List<ChunkBorderIndex.SpillBlock> spills = borderIndex.takeSpillover(cx, cz);
        if (spills != null && !spills.isEmpty()) {
            for (int i = 0, n = spills.size(); i < n; i++) {
                ChunkBorderIndex.SpillBlock sb = spills.get(i);
                int si = (sb.y() >> 4) - minSectionY;
                if (si < 0 || si >= sectionCount) continue;
                LevelChunkSection sec = snap.sections[si];
                if (sec == solidStoneSection) continue;
                if (sec == null) {
                    sec = new LevelChunkSection(
                        containerFactory.createForBlockStates(),
                        templates.singleBiomeContainerFor(domBiome)
                    );
                    snap.sections[si] = sec;
                }
                int ly = sb.y() & 15;
                if (sec.getBlockState(sb.x(), ly, sb.z()).isAir()) {
                    sec.setBlockState(sb.x(), ly, sb.z(), sb.state(), false);
                    int col = (sb.z() << 4) | sb.x();
                    int ny = sb.y() + 1;
                    if (ny > surface[col]) {
                        surface[col] = ny;
                        if (ny > maxSurfaceY) maxSurfaceY = ny;
                    }
                }
            }
        }

        snap.heights.put(Heightmap.Types.WORLD_SURFACE,
            sc.packHeightmapPooled(surface, minY, level.getHeight(), heightBits));
        if (model.hasSky()) {
            lighting.fillSkyLight(snap, surface, minSurfaceY, maxSurfaceY, snap.sections, sc);
        }
        if (dualBandDisjoint) {
            synthesizeUndergroundBand(snap, cx, cz, ugMinY, ugMaxY, collapseBelowSec, ugHint, sc);
        } else if (ugMerged && undergroundHints != null && ugHint != null) {
            int ugStartSec = Math.max(0, (ugMinY >> 4) - minSectionY);
            int ugEndSec = Math.min(sectionCount, (ugMaxY >> 4) - minSectionY);
            undergroundHints.propagateFromSynthetic(
                cx, cz, ugHint, snap.sections, solidStoneSection,
                minY, minSectionY, ugStartSec, ugEndSec, onUndergroundWavefrontUpgrade
            );
        }
        lighting.fillBlockLight(cx, cz, snap, sc.lightQueue, sc);
        borderIndex.publishSynthetic(cx, cz, snap, sectionCount, ChunkBorderIndex.TAG_NORMAL, domBiome);
        return snap;
    }

    private void synthesizeUndergroundBand(
        SkyChunkEncoder.Snapshot snap,
        int cx, int cz,
        int ugMinY, int ugMaxY,
        int collapseBelowSec,
        UndergroundPortalIndex.Hint ugHint,
        ChunkSynthesizer.Scratch sc
    ) {
        // Hard invariant: preserve at least one full 16-block solidStoneSection barrier below the surface band.
        int maxUgSecExclusive = Math.min(sectionCount, collapseBelowSec - 1);
        int ugStartSec = (ugMinY >> 4) - minSectionY;
        if (ugStartSec >= maxUgSecExclusive) return;

        List<StructureStart> ugStarts = ugHint.starts();
        StructureManager ugPlaceSm = (!ugStarts.isEmpty() && structureCache != null)
            ? structureCache.managerFor(ugStarts) : noOpStructures;
        StructureManager ugNoiseSm = (ugPlaceSm == noOpStructures || !StructureIndex.needsBeardifier(ugStarts))
            ? noOpStructures : ugPlaceSm;
        LevelHeightAccessor ugAccessor = LevelHeightAccessor.create(ugMinY, ugMaxY - ugMinY);
        ProtoChunk ugProto = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, ugAccessor, containerFactory, null);
        noiseGenerator.createBiomes(randomState, Blender.empty(), ugNoiseSm, ugProto).join();
        ugProto.setPersistedStatus(ChunkStatus.BIOMES);

        if (!SynthNmsAdapter.runNoiseAndSurface(noiseGenerator, genContext, randomState, biomeManager, biomeRegistry, ugProto, ugNoiseSm, cx, cz)) {
            return;
        }

        LevelChunkSection[] ugSections = ugProto.getSections();
        int ugUniqueCount = (vanillaDecorator != null)
            ? sc.collectUniqueBiomes(ugSections) : 0;

        boolean needUgStruct = !ugStarts.isEmpty() && structureCache != null;
        boolean needUgDecor = vanillaDecorator != null && ugUniqueCount > 0;
        if (needUgStruct || needUgDecor) {
            IsolatedChunkGenLevel ugLevel = new IsolatedChunkGenLevel(level, ugProto, cx, cz, seaLevel, model.belowBandFiller(), null);
            if (needUgStruct) {
                structureCache.placeStructures(ugProto, ugLevel, cx, cz, ugStarts, ugPlaceSm);
            }
            if (needUgDecor) {
                vanillaDecorator.decorate(ugProto, ugLevel, cx, cz, sc.uniqueBiomes, ugUniqueCount, false);
            }
        }

        for (int i = 0; i < ugSections.length; i++) {
            int dst = ugStartSec + i;
            if (dst < 0 || dst >= maxUgSecExclusive) continue;
            LevelChunkSection s = ugSections[i];
            snap.sections[dst] = (s != null && !s.hasOnlyAir()) ? s : null;
        }

        if (undergroundHints != null) {
            undergroundHints.propagateFromSynthetic(
                cx, cz, ugHint, snap.sections, solidStoneSection,
                minY, minSectionY, ugStartSec, maxUgSecExclusive, onUndergroundWavefrontUpgrade
            );
        }
    }

}
