package dev.skyhorizons.chunk;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.ticks.ProtoChunkTicks;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.bukkit.craftbukkit.generator.CustomChunkGenerator;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntBinaryOperator;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/**
 * Neighbor-Aware Wavefront Surface &amp; Cavern Synthesizer (VBSE v2) for ungenerated horizon chunks.
 *
 * <p>Core architecture:
 * <ul>
 *   <li><b>Data-driven topology ({@link WorldModel})</b>: zero dimension-name or environment hardcoding;
 *       auto-adapts to Overworld, Nether, End, floating islands, sealed caverns, and hybrid
 *       land-plus-floating-island dimensions via {@code DimensionType}, {@code NoiseGeneratorSettings},
 *       startup high-altitude density probing, and online real-chunk self-calibration.</li>
 *   <li><b>Neighbor synergy ({@link ChunkBorderIndex})</b>: lock-free Starlight {@code SWMRNibbleArray}
 *       real-neighbor block-light halos, synthetic neighbor light halos, cross-chunk tree canopy/roof
 *       spillover stitching, and coherent void/deep-ocean fast-path inheritance.</li>
 *   <li><b>Self-verifying solid-floor sealing</b>: collapses only below verified air-free rock sections,
 *       preventing floating islands/arches from turning into stone pillars while blocking Iris/OptiFine
 *       shadow-map light leaks on normal land.</li>
 *   <li><b>Wavefront underground portal propagation</b>: demand-driven dual-band cavern synthesis with
 *       dynamic multi-hop wavefront propagation that halts immediately when a cave closes.</li>
 * </ul>
 */
public final class SurfaceSynthesizer {
    public enum Strategy {
        DISABLED,
        VOID,
        NOISE_3D,
        FLAT,
        COLUMN_2_5D
    }

    private static final DataLayer FULL_SKY_LIGHT = createFullSkyLayer();
    private static final Predicate<BlockState> LIGHT_EMITTER = state -> state.getLightEmission() > 0;
    private static final Predicate<BlockState> NON_FULL_LIGHT = state -> state.getLightEmission() < 15;
    private static final Predicate<BlockState> IS_WATER = state -> state.getBlock() == Blocks.WATER;
    private static final Predicate<BlockState> NOT_WATER = state -> state.getBlock() != Blocks.WATER;
    private static final Predicate<BlockState> IS_AIR = BlockState::isAir;
    private static final int DIR_NONE = 0, DIR_NEG_X = 1, DIR_POS_X = 2, DIR_NEG_Z = 3, DIR_POS_Z = 4, DIR_NEG_Y = 5, DIR_POS_Y = 6;
    private static final int DEEP_OCEAN_DEPTH = 14;

    private static final class Scratch {
        final int[] surface256 = new int[256];
        final int[] lightQueue = new int[8192];
        final boolean[] secHasAir = new boolean[64];
        @SuppressWarnings("unchecked")
        final Holder<Biome>[] biomes4x4 = new Holder[16];
        @SuppressWarnings("unchecked")
        final Holder<Biome>[] uniqueBiomes = new Holder[16];
        int minEst, maxEst, uniqueCount;
        boolean hasEstimate, voidChunk, deepOcean;
        List<StructureStart> affectingStarts;
        UndergroundHintIndex.Hint ugHint;
        final int[] grid5x5 = new int[25];
        final int[] heights256 = new int[256];
        // Pooled zero-allocation synthesis buffers (reused on wire-packing hot path).
        SkyChunkEncoder.Snapshot reusableSnap;
        DataLayer[] skyLayerPool;
        DataLayer[] blockLayerPool;
        SimpleBitStorage heightStorage;
        int heightStorageBits;

        SkyChunkEncoder.Snapshot borrowSnapshot(int sectionCount) {
            if (reusableSnap == null || reusableSnap.sections.length != sectionCount) {
                reusableSnap = new SkyChunkEncoder.Snapshot(sectionCount);
            } else {
                reusableSnap.reset();
            }
            return reusableSnap;
        }

        DataLayer borrowSkyLayer(int sectionIndex, int sectionCount, int zeroLimit) {
            if (skyLayerPool == null || skyLayerPool.length < sectionCount) {
                skyLayerPool = new DataLayer[sectionCount];
            }
            DataLayer l = skyLayerPool[sectionIndex];
            if (l == null) {
                l = new DataLayer();
                skyLayerPool[sectionIndex] = l;
            } else if (zeroLimit > 0) {
                Arrays.fill(l.getData(), 0, zeroLimit, (byte) 0);
            }
            return l;
        }

        DataLayer borrowBlockLayer(int sectionIndex, int sectionCount) {
            if (blockLayerPool == null || blockLayerPool.length < sectionCount) {
                blockLayerPool = new DataLayer[sectionCount];
            }
            DataLayer l = blockLayerPool[sectionIndex];
            if (l == null) {
                l = new DataLayer();
                blockLayerPool[sectionIndex] = l;
            } else {
                Arrays.fill(l.getData(), (byte) 0);
            }
            return l;
        }

        long[] packHeightmapPooled(int[] surface, int minY, int maxVal, int heightBits) {
            if (heightStorage == null || heightStorageBits != heightBits) {
                heightStorage = new SimpleBitStorage(heightBits, 256);
                heightStorageBits = heightBits;
            }
            for (int i = 0; i < 256; i++) {
                int rel = surface[i] - minY;
                if (rel < 0) rel = 0;
                else if (rel > maxVal) rel = maxVal;
                heightStorage.set(i, rel);
            }
            return heightStorage.getRaw();
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    // Cross-version MethodHandles supporting both MC 26.1.x and MC 26.3+.
    private static final MethodHandle NOISE_FILL_26_1 = resolveFillFromNoise26_1();
    private static final MethodHandle NOISE_SURFACE_26_1 = resolveBuildSurface26_1();
    private static final MethodHandle NOISE_TERRAIN_26_3 = resolveBuildTerrain26_3();
    private static final MethodHandle CLIMATE_SAMPLER_26_1 = resolveClimateSampler26_1();
    private static final MethodHandle CLIMATE_SAMPLER_26_3 = resolveClimateSampler26_3();
    private static final Object EMPTY_SAMPLER_CONTEXT = resolveEmptySamplerContext();
    private static final MethodHandle BIOME_GET_26_1 = resolveBiomeGet26_1();
    private static final MethodHandle BIOME_RESOLVER_26_3 = resolveBiomeResolver26_3();
    private static final MethodHandle BIOME_MANAGER_WITH_SOURCE = resolveBiomeManagerWithSource();

    private static final boolean HAS_NOISE_3D_26_1 = NOISE_FILL_26_1 != null && NOISE_SURFACE_26_1 != null;
    private static final boolean HAS_NOISE_3D_26_3 = NOISE_TERRAIN_26_3 != null;

    private static MethodHandle resolveFillFromNoise26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                NoiseBasedChunkGenerator.class, "fillFromNoise",
                MethodType.methodType(CompletableFuture.class, Blender.class, RandomState.class, StructureManager.class, ChunkAccess.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveBuildSurface26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                NoiseBasedChunkGenerator.class, "buildSurface",
                MethodType.methodType(void.class, ChunkAccess.class, WorldGenerationContext.class, RandomState.class,
                    StructureManager.class, BiomeManager.class, Registry.class, Blender.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveBuildTerrain26_3() {
        try {
            Class<?> wgr = Class.forName("net.minecraft.server.level.WorldGenRegion");
            return MethodHandles.publicLookup().findVirtual(
                NoiseBasedChunkGenerator.class, "buildTerrain",
                MethodType.methodType(CompletableFuture.class, ChunkAccess.class, Blender.class, RandomState.class,
                    StructureManager.class, BiomeManager.class, wgr, Set.class)
            );
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveClimateSampler26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                RandomState.class, "sampler", MethodType.methodType(Climate.Sampler.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveClimateSampler26_3() {
        try {
            Class<?> ctxClass = Class.forName("net.minecraft.world.level.levelgen.densityfunction.SamplerContext");
            return MethodHandles.publicLookup().findVirtual(
                RandomState.class, "createClimateSampler", MethodType.methodType(Climate.Sampler.class, ctxClass)
            );
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static Object resolveEmptySamplerContext() {
        try {
            Class<?> ctxClass = Class.forName("net.minecraft.world.level.levelgen.densityfunction.SamplerContext");
            for (String field : new String[]{"EMPTY", "DEFAULT"}) {
                try {
                    return ctxClass.getField(field).get(null);
                } catch (NoSuchFieldException ignored) {}
            }
            for (var m : ctxClass.getMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == ctxClass) {
                    return m.invoke(null);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static MethodHandle resolveBiomeGet26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                BiomeSource.class, "getNoiseBiome",
                MethodType.methodType(Holder.class, int.class, int.class, int.class, Climate.Sampler.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveBiomeResolver26_3() {
        try {
            Class<?> resolverClass = Class.forName("net.minecraft.world.level.biome.BiomeResolver");
            return MethodHandles.publicLookup().findVirtual(
                BiomeSource.class, "createUncachedResolver",
                MethodType.methodType(resolverClass, RandomState.class)
            );
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveBiomeManagerWithSource() {
        var lookup = MethodHandles.publicLookup();
        for (String ifaceName : new String[]{
            "net.minecraft.world.level.biome.BiomeManager$NoiseBiomeSource",
            "net.minecraft.world.level.biome.BiomeResolver"
        }) {
            try {
                Class<?> iface = Class.forName(ifaceName);
                MethodHandle mh = lookup.findVirtual(
                    BiomeManager.class, "withDifferentSource",
                    MethodType.methodType(BiomeManager.class, iface)
                );
                return mh.asType(MethodType.methodType(BiomeManager.class, BiomeManager.class, ChunkAccess.class));
            } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException ignored) {}
        }
        return null;
    }

    @FunctionalInterface
    private interface QuartBiomeLookup {
        Holder<Biome> getNoiseBiome(int qx, int qy, int qz);
    }

    @SuppressWarnings("unchecked")
    private static QuartBiomeLookup resolveNoiseBiomeSource(BiomeSource biomeSource, RandomState randomState, Climate.Sampler sampler) {
        if (BIOME_GET_26_1 != null && sampler != null) {
            return (qx, qy, qz) -> {
                try {
                    return (Holder<Biome>) BIOME_GET_26_1.invoke(biomeSource, qx, qy, qz, sampler);
                } catch (RuntimeException | Error e) {
                    throw e;
                } catch (Throwable t) {
                    throw new IllegalStateException(t);
                }
            };
        }
        if (BIOME_RESOLVER_26_3 != null) {
            try {
                Object resolver = BIOME_RESOLVER_26_3.invoke(biomeSource, randomState);
                MethodHandle getMethod = MethodHandles.publicLookup().findVirtual(
                    resolver.getClass(), "getNoiseBiome",
                    MethodType.methodType(Holder.class, int.class, int.class, int.class)
                ).bindTo(resolver);
                return (qx, qy, qz) -> {
                    try {
                        return (Holder<Biome>) getMethod.invoke(qx, qy, qz);
                    } catch (RuntimeException | Error e) {
                        throw e;
                    } catch (Throwable t) {
                        throw new IllegalStateException(t);
                    }
                };
            } catch (Throwable ignored) {}
        }
        return null;
    }

    static BiomeManager biomeManagerForChunk(BiomeManager base, ChunkAccess chunk) {
        if (BIOME_MANAGER_WITH_SOURCE == null) return base;
        try {
            return (BiomeManager) BIOME_MANAGER_WITH_SOURCE.invokeExact(base, chunk);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            return base;
        }
    }

    private static Climate.Sampler resolveSampler(RandomState randomState) {
        try {
            if (CLIMATE_SAMPLER_26_1 != null) {
                return (Climate.Sampler) CLIMATE_SAMPLER_26_1.invoke(randomState);
            }
            if (CLIMATE_SAMPLER_26_3 != null && EMPTY_SAMPLER_CONTEXT != null) {
                return (Climate.Sampler) CLIMATE_SAMPLER_26_3.invoke(randomState, EMPTY_SAMPLER_CONTEXT);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static DataLayer createFullSkyLayer() {
        byte[] bytes = new byte[2048];
        Arrays.fill(bytes, (byte) 0xFF);
        return new DataLayer(bytes);
    }

    // Blocks all StructureManager lookups across MC 26.1.x and MC 26.3+ so Beardifier returns EMPTY immediately.
    private static final class NoOpStructureManager extends StructureManager {
        NoOpStructureManager(ServerLevel level) {
            super(level, new WorldOptions(level.getSeed(), false, false), null);
        }

        public List<StructureStart> startsForStructure(ChunkPos pos, Predicate<Structure> predicate) { return List.of(); }
        public List<StructureStart> startsForStructure(SectionPos sectionPos, Structure structure) { return List.of(); }
        public boolean hasAnyStructureAt(BlockPos pos) { return false; }
        public List<StructureStart> startsForStructure(int cx, int cz, Predicate<Structure> predicate) { return List.of(); }
        public List<StructureStart> startsForStructure(int cx, int cz, Predicate<Structure> predicate, LevelAccessor level) { return List.of(); }
        public List<StructureStart> startsForStructure(int cx, int cz, Structure structure) { return List.of(); }

        @Override
        public boolean shouldGenerateStructures() {
            return false;
        }
    }

    private final ServerLevel level;
    private final SkyChunkEncoder encoder;
    private final PalettedContainerFactory containerFactory;
    private final Strategy strategy;
    private final ChunkGenerator generator;
    private final NoiseBasedChunkGenerator noiseGenerator;
    private final RandomState randomState;
    private final QuartBiomeLookup noiseBiomeSource;
    private final NoOpStructureManager noOpStructures;
    private final WorldGenerationContext genContext;
    private final BiomeManager biomeManager;
    private final Registry<Biome> biomeRegistry;
    private final Set<Biome> frozenBiomes;
    private final WorldModel model;
    private final ChunkBorderIndex borderIndex = new ChunkBorderIndex();
    private final ConcurrentHashMap<Biome, PalettedContainer<Holder<Biome>>> singleBiomeContainers = new ConcurrentHashMap<>(16);
    private final int minY;
    private final int maxY;
    private final int heightBits;
    private final int minSectionY;
    private final int sectionCount;
    private final int seaLevel;
    private final boolean treesEnabled;
    private final SyntheticStructureCache structureCache;
    private final VanillaSurfaceDecorator vanillaDecorator;
    private final UndergroundHintIndex undergroundHints;
    private final LongConsumer onUndergroundWavefrontUpgrade;
    private final IntBinaryOperator surfaceEstimator;

    // Shared immutable single-value underground solid filler section (11 serialized bytes; blocks shader light leaks).
    private final LevelChunkSection solidStoneSection;
    private final byte[] solidStoneBytes;

    // Prebaked immutable deep-ocean block containers, heightmap, skylight, and per-biome compiled wire templates.
    private final PalettedContainer<BlockState> solidWaterStates;
    private final PalettedContainer<BlockState> deepOceanTopStates;
    private final PalettedContainer<BlockState> deepOceanBedStates;
    private final int deepOceanBedSec;
    private final int deepOceanTopSec;
    private final long[] deepOceanHeightmap;
    private final DataLayer[] deepOceanSkyLight;
    private final ConcurrentHashMap<Biome, LevelChunkSection[]> deepOceanByBiome;
    private final ConcurrentHashMap<Biome, ChunkFrame.EmptyTemplate> deepOceanTemplates;

    // Pre-compiled wire template for FlatLevelSource worlds.
    private final ChunkFrame.EmptyTemplate flatWireTemplate;

    public SurfaceSynthesizer(ServerLevel level, SkyChunkEncoder encoder, boolean enabled, boolean structuresEnabled, boolean treesEnabled) {
        this(level, encoder, enabled, structuresEnabled, treesEnabled, null, null);
    }

    public SurfaceSynthesizer(ServerLevel level, SkyChunkEncoder encoder, boolean enabled, boolean structuresEnabled, boolean treesEnabled, UndergroundHintIndex undergroundHints) {
        this(level, encoder, enabled, structuresEnabled, treesEnabled, undergroundHints, null);
    }

    public SurfaceSynthesizer(
        ServerLevel level,
        SkyChunkEncoder encoder,
        boolean enabled,
        boolean structuresEnabled,
        boolean treesEnabled,
        UndergroundHintIndex undergroundHints,
        LongConsumer onUndergroundWavefrontUpgrade
    ) {
        this.level = level;
        this.undergroundHints = undergroundHints;
        this.onUndergroundWavefrontUpgrade = onUndergroundWavefrontUpgrade;
        this.encoder = encoder;
        this.containerFactory = level.palettedContainerFactory();
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();

        if (!enabled) {
            this.model = null;
            this.minY = level.getMinY();
            this.maxY = minY + level.getHeight() - 1;
            this.heightBits = Mth.ceillog2(level.getHeight() + 1);
            this.strategy = Strategy.DISABLED;
            this.generator = null;
            this.noiseGenerator = null;
            this.randomState = null;
            this.noiseBiomeSource = null;
            this.noOpStructures = null;
            this.genContext = null;
            this.biomeManager = null;
            this.biomeRegistry = null;
            this.frozenBiomes = Set.of();
            this.seaLevel = 63;
            this.treesEnabled = false;
            this.structureCache = null;
            this.vanillaDecorator = null;
            this.surfaceEstimator = null;
            this.solidStoneSection = null;
            this.solidStoneBytes = null;
            this.solidWaterStates = null;
            this.deepOceanTopStates = null;
            this.deepOceanBedStates = null;
            this.deepOceanBedSec = 0;
            this.deepOceanTopSec = 0;
            this.deepOceanHeightmap = null;
            this.deepOceanSkyLight = null;
            this.deepOceanByBiome = null;
            this.deepOceanTemplates = null;
            this.flatWireTemplate = null;
            return;
        }

        var chunkSource = level.getChunkSource();
        ChunkGenerator unwrapped = unwrapGenerator(chunkSource.getGenerator());
        this.generator = unwrapped;
        this.randomState = chunkSource.randomState();
        this.model = WorldModel.introspect(level, unwrapped, this.randomState);
        this.minY = model.minY();
        this.maxY = minY + model.worldHeight() - 1;
        this.heightBits = Mth.ceillog2(model.worldHeight() + 1);
        this.seaLevel = model.seaLevel();
        this.biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        this.frozenBiomes = buildFrozenBiomeSet(this.biomeRegistry);

        Climate.Sampler climateSampler = resolveSampler(this.randomState);
        this.noiseBiomeSource = resolveNoiseBiomeSource(unwrapped.getBiomeSource(), this.randomState, climateSampler);
        this.treesEnabled = treesEnabled;
        this.surfaceEstimator = !model.hasCeiling() ? resolveSurfaceEstimator(this.randomState) : null;

        SyntheticStructureCache sc = structuresEnabled
            ? new SyntheticStructureCache(level, unwrapped, this.randomState, climateSampler, model.hasCeiling())
            : null;
        this.structureCache = (sc != null && sc.isUsable()) ? sc : null;

        VanillaSurfaceDecorator vd = treesEnabled
            ? new VanillaSurfaceDecorator(level, unwrapped)
            : null;
        this.vanillaDecorator = (vd != null && vd.isUsable()) ? vd : null;

        Holder<Biome> defaultBiome = model.fallbackBiome();
        this.solidStoneSection = new LevelChunkSection(
            new PalettedContainer<>(model.defaultBlock(), containerFactory.blockStatesStrategy()),
            new PalettedContainer<>(defaultBiome, containerFactory.biomeStrategy())
        );
        this.solidStoneSection.recalcBlockCounts();
        this.solidStoneBytes = encoder.preEncodeSection(this.solidStoneSection);

        if (model.allowDeepFluidTemplate()) {
            this.solidWaterStates = new PalettedContainer<>(Blocks.WATER.defaultBlockState(), containerFactory.blockStatesStrategy());
            this.deepOceanTopStates = buildDeepOceanTopStates();
            this.deepOceanBedStates = buildDeepOceanBedStates();
            this.deepOceanBedSec = ((seaLevel - DEEP_OCEAN_DEPTH) >> 4) - minSectionY;
            this.deepOceanTopSec = ((seaLevel - 1) >> 4) - minSectionY;
            this.deepOceanByBiome = new ConcurrentHashMap<>(8);
            this.deepOceanTemplates = new ConcurrentHashMap<>(8);

            int[] oceanSurface = new int[256];
            Arrays.fill(oceanSurface, seaLevel);
            this.deepOceanHeightmap = packHeightmap(oceanSurface);
            LevelChunkSection[] defaultOceanStack = buildDeepOceanStack(
                new PalettedContainer<>(defaultBiome, containerFactory.biomeStrategy()));
            SkyChunkEncoder.Snapshot tmp = new SkyChunkEncoder.Snapshot(sectionCount);
            if (model.hasSky()) {
                fillSyntheticSkyLightFromArray(tmp, oceanSurface, seaLevel, seaLevel, defaultOceanStack);
            }
            this.deepOceanSkyLight = model.hasSky() ? tmp.sky : null;
        } else {
            this.solidWaterStates = null;
            this.deepOceanTopStates = null;
            this.deepOceanBedStates = null;
            this.deepOceanBedSec = 0;
            this.deepOceanTopSec = 0;
            this.deepOceanHeightmap = null;
            this.deepOceanSkyLight = null;
            this.deepOceanByBiome = null;
            this.deepOceanTemplates = null;
        }

        if (unwrapped instanceof NoiseBasedChunkGenerator nbcg && (HAS_NOISE_3D_26_1 || HAS_NOISE_3D_26_3)) {
            this.noiseGenerator = nbcg;
            this.noOpStructures = new NoOpStructureManager(level);
            this.genContext = new WorldGenerationContext(nbcg, level, level);
            this.biomeManager = level.getBiomeManager();
            this.flatWireTemplate = null;
            this.strategy = Strategy.NOISE_3D;
        } else if (unwrapped instanceof FlatLevelSource flat) {
            this.noiseGenerator = null;
            this.noOpStructures = null;
            this.genContext = null;
            this.biomeManager = null;
            List<BlockState> layers = flat.settings().getLayers();
            int topNonAir = -1;
            for (int i = Math.min(layers.size(), level.getHeight()) - 1; i >= 0; i--) {
                BlockState s = layers.get(i);
                if (s != null && !s.isAir()) {
                    topNonAir = i;
                    break;
                }
            }
            if (topNonAir < 0) {
                this.strategy = Strategy.VOID;
                this.flatWireTemplate = null;
            } else {
                this.strategy = Strategy.FLAT;
                this.flatWireTemplate = buildFlatWireTemplate(flat, layers, topNonAir);
            }
        } else {
            this.noiseGenerator = null;
            this.noOpStructures = null;
            this.genContext = null;
            this.biomeManager = null;
            this.flatWireTemplate = null;
            this.strategy = looksLikeVoidGenerator(unwrapped) ? Strategy.VOID : Strategy.COLUMN_2_5D;
        }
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

    private static ChunkGenerator unwrapGenerator(ChunkGenerator gen) {
        int depth = 0;
        while (gen instanceof CustomChunkGenerator custom && depth++ < 4) {
            ChunkGenerator delegate = custom.getDelegate();
            if (delegate == null || delegate == gen) break;
            gen = delegate;
        }
        return gen;
    }

    private boolean looksLikeVoidGenerator(ChunkGenerator gen) {
        try {
            if (gen.getBaseHeight(0, 0, Heightmap.Types.WORLD_SURFACE_WG, level, randomState) > minY) return false;
            if (gen.getBaseHeight(64, 64, Heightmap.Types.WORLD_SURFACE_WG, level, randomState) > minY) return false;
            if (gen.getBaseHeight(-64, 64, Heightmap.Types.WORLD_SURFACE_WG, level, randomState) > minY) return false;
            if (gen.getBaseHeight(64, -64, Heightmap.Types.WORLD_SURFACE_WG, level, randomState) > minY) return false;
            return true;
        } catch (RuntimeException | LinkageError ignored) {
            return true;
        }
    }

    public Strategy strategy() {
        return strategy;
    }

    public boolean isActive() {
        return strategy != Strategy.DISABLED && strategy != Strategy.VOID;
    }

    public boolean supportsUndergroundHints() {
        return model != null && model.supportsUndergroundHints();
    }

    public WorldModel worldModel() {
        return model;
    }

    public ChunkFrame synthesize(int cx, int cz) {
        return switch (strategy) {
            case DISABLED, VOID -> encoder.empty;
            case NOISE_3D -> synthesizeNoise3D(cx, cz);
            case FLAT -> synthesizeFlat(cx, cz);
            case COLUMN_2_5D -> synthesizeColumn25D(cx, cz);
        };
    }

    private long[] packHeightmap(int[] surface) {
        SimpleBitStorage storage = new SimpleBitStorage(heightBits, 256);
        int maxVal = level.getHeight();
        for (int i = 0; i < 256; i++) {
            int rel = surface[i] - minY;
            if (rel < 0) rel = 0;
            else if (rel > maxVal) rel = maxVal;
            storage.set(i, rel);
        }
        return storage.getRaw();
    }

    private static IntBinaryOperator resolveSurfaceEstimator(RandomState randomState) {
        if (randomState == null) return null;
        var lookup = MethodHandles.publicLookup();
        // MC 26.1.x: randomState.router().preliminarySurfaceLevel().compute(new SinglePointContext(x, 0, z))
        try {
            MethodHandle routerMh = lookup.findVirtual(RandomState.class, "router",
                MethodType.methodType(Class.forName("net.minecraft.world.level.levelgen.NoiseRouter")));
            Object router = routerMh.invoke(randomState);
            Class<?> dfClass = Class.forName("net.minecraft.world.level.levelgen.DensityFunction");
            MethodHandle prelimMh = lookup.findVirtual(router.getClass(), "preliminarySurfaceLevel", MethodType.methodType(dfClass));
            Object prelimFn = prelimMh.invoke(router);
            Class<?> ctxIface = Class.forName("net.minecraft.world.level.levelgen.DensityFunction$FunctionContext");
            Class<?> singleCtx = Class.forName("net.minecraft.world.level.levelgen.DensityFunction$SinglePointContext");
            MethodHandle ctxCtor = lookup.findConstructor(singleCtx, MethodType.methodType(void.class, int.class, int.class, int.class));
            MethodHandle computeMh = lookup.findVirtual(dfClass, "compute", MethodType.methodType(double.class, ctxIface)).bindTo(prelimFn);
            return (bx, bz) -> {
                try {
                    Object ctx = ctxCtor.invoke(bx, 0, bz);
                    return (int) Math.floor((double) computeMh.invoke(ctx));
                } catch (Throwable t) {
                    return Integer.MIN_VALUE;
                }
            };
        } catch (Throwable ignored) {}

        // MC 26.3+: randomState.sampleBlockValueUncached(router.chunkSurfaceLevel(), x, 0, z)
        try {
            var routerField = RandomState.class.getDeclaredField("router");
            routerField.setAccessible(true);
            Object router = routerField.get(randomState);
            Class<?> dfClass = Class.forName("net.minecraft.world.level.levelgen.densityfunction.DensityFunction");
            MethodHandle surfMh = lookup.findVirtual(router.getClass(), "chunkSurfaceLevel", MethodType.methodType(dfClass));
            Object surfFn = surfMh.invoke(router);
            MethodHandle sampleMh = lookup.findVirtual(RandomState.class, "sampleBlockValueUncached",
                MethodType.methodType(float.class, dfClass, int.class, int.class, int.class)).bindTo(randomState).bindTo(surfFn);
            return (bx, bz) -> {
                try {
                    return (int) Math.floor((float) sampleMh.invoke(bx, 0, bz));
                } catch (Throwable t) {
                    return Integer.MIN_VALUE;
                }
            };
        } catch (Throwable ignored) {}

        return null;
    }

    private PalettedContainer<BlockState> buildDeepOceanTopStates() {
        int topLocalY = (seaLevel - 1) & 15;
        PalettedContainer<BlockState> blocks = containerFactory.createForBlockStates();
        BlockState water = Blocks.WATER.defaultBlockState();
        for (int y = 0; y <= topLocalY; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    blocks.getAndSetUnchecked(x, y, z, water);
                }
            }
        }
        return blocks;
    }

    private PalettedContainer<BlockState> buildDeepOceanBedStates() {
        int bedLocalY = (seaLevel - DEEP_OCEAN_DEPTH) & 15;
        PalettedContainer<BlockState> blocks = containerFactory.createForBlockStates();
        BlockState rock = model.defaultBlock();
        BlockState gravel = Blocks.GRAVEL.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        for (int y = 0; y < 16; y++) {
            BlockState st = y > bedLocalY ? water : (y >= bedLocalY - 1 ? gravel : rock);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    blocks.getAndSetUnchecked(x, y, z, st);
                }
            }
        }
        return blocks;
    }

    private LevelChunkSection[] buildDeepOceanStack(PalettedContainer<Holder<Biome>> biomes) {
        LevelChunkSection[] sections = new LevelChunkSection[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            if (i < deepOceanBedSec) {
                sections[i] = solidStoneSection;
            } else if (i == deepOceanBedSec && deepOceanBedSec < deepOceanTopSec) {
                LevelChunkSection sec = new LevelChunkSection(deepOceanBedStates, biomes);
                sec.recalcBlockCounts();
                sections[i] = sec;
            } else if (i > deepOceanBedSec && i < deepOceanTopSec) {
                LevelChunkSection sec = new LevelChunkSection(solidWaterStates, biomes);
                sec.recalcBlockCounts();
                sections[i] = sec;
            } else if (i == deepOceanTopSec) {
                LevelChunkSection sec = new LevelChunkSection(deepOceanTopStates, biomes);
                sec.recalcBlockCounts();
                sections[i] = sec;
            }
        }
        return sections;
    }

    private SkyChunkEncoder.Snapshot buildDeepOceanFast(Holder<Biome>[] biomes4x4, Holder<Biome>[] uniqueBiomes, int uniqueCount) {
        SkyChunkEncoder.Snapshot snap = new SkyChunkEncoder.Snapshot(sectionCount);
        if (uniqueCount == 1) {
            Holder<Biome> single = uniqueBiomes[0];
            LevelChunkSection[] cached = deepOceanByBiome.computeIfAbsent(single.value(),
                b -> buildDeepOceanStack(new PalettedContainer<>(single, containerFactory.biomeStrategy())));
            System.arraycopy(cached, 0, snap.sections, 0, sectionCount);
        } else {
            PalettedContainer<Holder<Biome>> shared = buildProjectedBiomeContainer(biomes4x4);
            LevelChunkSection[] built = buildDeepOceanStack(shared);
            System.arraycopy(built, 0, snap.sections, 0, sectionCount);
        }
        snap.heights.put(Heightmap.Types.WORLD_SURFACE, deepOceanHeightmap);
        if (model.hasSky() && deepOceanSkyLight != null) {
            System.arraycopy(deepOceanSkyLight, 0, snap.sky, 0, deepOceanSkyLight.length);
        }
        return snap;
    }

    private PalettedContainer<Holder<Biome>> buildProjectedBiomeContainer(Holder<Biome>[] biomes4x4) {
        PalettedContainer<Holder<Biome>> container = containerFactory.createForBiomes();
        for (int qz = 0; qz < 4; qz++) {
            int row = qz << 2;
            for (int qx = 0; qx < 4; qx++) {
                Holder<Biome> h = biomes4x4[row | qx];
                for (int qy = 0; qy < 4; qy++) {
                    container.getAndSetUnchecked(qx, qy, qz, h);
                }
            }
        }
        return container;
    }

    private ChunkFrame.EmptyTemplate deepOceanTemplateFor(Holder<Biome> single) {
        return deepOceanTemplates.computeIfAbsent(single.value(), b -> {
            SkyChunkEncoder.Snapshot snap = new SkyChunkEncoder.Snapshot(sectionCount);
            LevelChunkSection[] stack = deepOceanByBiome.computeIfAbsent(b,
                k -> buildDeepOceanStack(new PalettedContainer<>(single, containerFactory.biomeStrategy())));
            System.arraycopy(stack, 0, snap.sections, 0, sectionCount);
            snap.fastSection = solidStoneSection;
            snap.fastSectionBytes = solidStoneBytes;
            snap.heights.put(Heightmap.Types.WORLD_SURFACE, deepOceanHeightmap);
            if (model.hasSky() && deepOceanSkyLight != null) {
                System.arraycopy(deepOceanSkyLight, 0, snap.sky, 0, deepOceanSkyLight.length);
            }
            return encoder.compileSyntheticTemplate(snap);
        });
    }

    private void prepareNoise3D(int cx, int cz, Scratch sc) {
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
            int centerH = generator.getBaseHeight((cx << 4) + 8, (cz << 4) + 8, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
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
            int hCenter = generator.getBaseHeight(bx + 8, bz + 8, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
            if (hCenter <= minY) {
                int hCorner = generator.getBaseHeight(bx + 2, bz + 2, Heightmap.Types.WORLD_SURFACE_WG, level, randomState);
                if (hCorner <= minY) {
                    sc.voidChunk = true;
                    return;
                }
            }
        }

        // Neighbor-coherent deep-ocean fast path: if >= 2 cardinal neighbors share a single deep-ocean biome,
        // verify with 1 center climate sample instead of 16.
        boolean deepOceanEligible = model.allowDeepFluidTemplate() && sc.ugHint == null && hasEstimate
            && maxEst <= seaLevel - DEEP_OCEAN_DEPTH && affectingStarts.isEmpty() && deepOceanTopStates != null;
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

    private ChunkFrame synthesizeNoise3D(int cx, int cz) {
        Scratch sc = SCRATCH.get();
        prepareNoise3D(cx, cz, sc);
        if (sc.voidChunk) {
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_VOID, null);
            return encoder.empty;
        }
        if (sc.deepOcean) {
            Holder<Biome> dom = sc.uniqueCount == 1 ? sc.uniqueBiomes[0] : null;
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_DEEP_OCEAN, dom);
            if (sc.uniqueCount == 1) {
                return encoder.instantiateSyntheticTemplate(deepOceanTemplateFor(sc.uniqueBiomes[0]), cx, cz);
            }
            SkyChunkEncoder.Snapshot oceanSnap = buildDeepOceanFast(sc.biomes4x4, sc.uniqueBiomes, sc.uniqueCount);
            oceanSnap.fastSection = solidStoneSection;
            oceanSnap.fastSectionBytes = solidStoneBytes;
            return encoder.packSynthetic(cx, cz, oceanSnap);
        }
        SkyChunkEncoder.Snapshot snap = synthesizeNoise3DCore(cx, cz, sc, true);
        return snap == null ? encoder.empty : encoder.packSynthetic(cx, cz, snap);
    }

    public SkyChunkEncoder.Snapshot synthesizeNoise3DSnapshot(int cx, int cz) {
        Scratch sc = SCRATCH.get();
        prepareNoise3D(cx, cz, sc);
        if (sc.voidChunk) {
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_VOID, null);
            return null;
        }
        if (sc.deepOcean) {
            Holder<Biome> dom = sc.uniqueCount == 1 ? sc.uniqueBiomes[0] : null;
            borderIndex.publishSynthetic(cx, cz, null, sectionCount, ChunkBorderIndex.TAG_DEEP_OCEAN, dom);
            return buildDeepOceanFast(sc.biomes4x4, sc.uniqueBiomes, sc.uniqueCount);
        }
        return synthesizeNoise3DCore(cx, cz, sc, false);
    }

    @SuppressWarnings("unchecked")
    private boolean runNoiseAndSurface(ProtoChunk proto, StructureManager sm, int cx, int cz) {
        try {
            if (HAS_NOISE_3D_26_1) {
                ((CompletableFuture<ChunkAccess>) NOISE_FILL_26_1.invoke(
                    noiseGenerator, Blender.empty(), randomState, sm, proto)).join();
                BiomeManager chunkBiomes = biomeManagerForChunk(biomeManager, proto);
                NOISE_SURFACE_26_1.invoke(
                    noiseGenerator, proto, genContext, randomState, sm, chunkBiomes, biomeRegistry, Blender.empty());
                return true;
            }
            if (HAS_NOISE_3D_26_3) {
                BiomeManager chunkBiomes = biomeManagerForChunk(biomeManager, proto);
                ((CompletableFuture<ChunkAccess>) NOISE_TERRAIN_26_3.invoke(
                    noiseGenerator, proto, Blender.empty(), randomState, sm, chunkBiomes, null, new HashSet<Holder<Biome>>())).join();
                return true;
            }
            return false;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Noise surface synthesis failed for " + cx + "," + cz, t);
        }
    }

    private int collectUniqueBiomes(LevelChunkSection[] sections, Holder<Biome>[] out) {
        int[] countBox = {0};
        for (int si = 0; si < sections.length && countBox[0] < out.length; si++) {
            sections[si].getBiomes().getAll(h -> {
                int n = countBox[0];
                if (n >= out.length) return;
                for (int u = 0; u < n; u++) {
                    if (out[u] == h) return;
                }
                out[n] = h;
                countBox[0] = n + 1;
            });
        }
        return countBox[0];
    }

    @SuppressWarnings("unchecked")
    private SkyChunkEncoder.Snapshot synthesizeNoise3DCore(int cx, int cz, Scratch sc, boolean reuseScratch) {
        List<StructureStart> affectingStarts = sc.affectingStarts;
        UndergroundHintIndex.Hint ugHint = sc.ugHint;
        Holder<Biome>[] biomes4x4 = sc.biomes4x4;
        Holder<Biome>[] uniqueBiomes = sc.uniqueBiomes;
        int uniqueCount = sc.uniqueCount;

        StructureManager placeSm = (affectingStarts.isEmpty() || structureCache == null) ? noOpStructures : structureCache.managerFor(affectingStarts);
        StructureManager noiseSm = (placeSm == noOpStructures || !SyntheticStructureCache.needsBeardifier(affectingStarts)) ? noOpStructures : placeSm;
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
                    noiseSm = (placeSm == noOpStructures || !SyntheticStructureCache.needsBeardifier(affectingStarts)) ? noOpStructures : placeSm;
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
                ? singleBiomeContainers.computeIfAbsent(
                    uniqueBiomes[0].value(), b -> new PalettedContainer<>(uniqueBiomes[0], containerFactory.biomeStrategy()))
                : buildProjectedBiomeContainer(biomes4x4);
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
            if (treesEnabled && vanillaDecorator != null) {
                uniqueCount = collectUniqueBiomes(protoSections, uniqueBiomes);
            }
        }
        proto.setPersistedStatus(ChunkStatus.BIOMES);

        if (!runNoiseAndSurface(proto, noiseSm, cx, cz)) {
            return null;
        }

        boolean needStructures = !affectingStarts.isEmpty() && structureCache != null;
        boolean needDecor = treesEnabled && vanillaDecorator != null && uniqueCount > 0;
        SingleChunkWorldGenLevel singleLevel = null;
        boolean primedHeightmaps = false;
        if (needStructures || needDecor) {
            singleLevel = new SingleChunkWorldGenLevel(level, proto, cx, cz, seaLevel, model.belowBandFiller(), borderIndex);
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

        SkyChunkEncoder.Snapshot snap = reuseScratch ? sc.borrowSnapshot(sectionCount) : new SkyChunkEncoder.Snapshot(sectionCount);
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
                        new PalettedContainer<>(domBiome, containerFactory.biomeStrategy())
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
            reuseScratch ? sc.packHeightmapPooled(surface, minY, level.getHeight(), heightBits) : packHeightmap(surface));
        if (model.hasSky()) {
            fillSyntheticSkyLightFromArray(snap, surface, minSurfaceY, maxSurfaceY, snap.sections, reuseScratch ? sc : null);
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
        fillSyntheticBlockLight(cx, cz, snap, sc.lightQueue, reuseScratch ? sc : null);
        borderIndex.publishSynthetic(cx, cz, snap, sectionCount, ChunkBorderIndex.TAG_NORMAL, domBiome);
        return snap;
    }

    private void synthesizeUndergroundBand(
        SkyChunkEncoder.Snapshot snap,
        int cx, int cz,
        int ugMinY, int ugMaxY,
        int collapseBelowSec,
        UndergroundHintIndex.Hint ugHint,
        Scratch sc
    ) {
        // Hard invariant: preserve at least one full 16-block solidStoneSection barrier below the surface band.
        int maxUgSecExclusive = Math.min(sectionCount, collapseBelowSec - 1);
        int ugStartSec = (ugMinY >> 4) - minSectionY;
        if (ugStartSec >= maxUgSecExclusive) return;

        List<StructureStart> ugStarts = ugHint.starts();
        StructureManager ugPlaceSm = (!ugStarts.isEmpty() && structureCache != null)
            ? structureCache.managerFor(ugStarts) : noOpStructures;
        StructureManager ugNoiseSm = (ugPlaceSm == noOpStructures || !SyntheticStructureCache.needsBeardifier(ugStarts))
            ? noOpStructures : ugPlaceSm;
        LevelHeightAccessor ugAccessor = LevelHeightAccessor.create(ugMinY, ugMaxY - ugMinY);
        ProtoChunk ugProto = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, ugAccessor, containerFactory, null);
        noiseGenerator.createBiomes(randomState, Blender.empty(), ugNoiseSm, ugProto).join();
        ugProto.setPersistedStatus(ChunkStatus.BIOMES);

        if (!runNoiseAndSurface(ugProto, ugNoiseSm, cx, cz)) {
            return;
        }

        LevelChunkSection[] ugSections = ugProto.getSections();
        int ugUniqueCount = (treesEnabled && vanillaDecorator != null)
            ? collectUniqueBiomes(ugSections, sc.uniqueBiomes) : 0;

        boolean needUgStruct = !ugStarts.isEmpty() && structureCache != null;
        boolean needUgDecor = treesEnabled && vanillaDecorator != null && ugUniqueCount > 0;
        if (needUgStruct || needUgDecor) {
            SingleChunkWorldGenLevel ugLevel = new SingleChunkWorldGenLevel(level, ugProto, cx, cz, seaLevel, model.belowBandFiller(), null);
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

    private ChunkFrame synthesizeFlat(int cx, int cz) {
        return encoder.instantiateSyntheticTemplate(flatWireTemplate, cx, cz);
    }

    /**
     * Minimal 2.5D bilinear fallback for custom non-NoiseBasedChunkGenerator worlds.
     */
    private ChunkFrame synthesizeColumn25D(int cx, int cz) {
        if (noiseBiomeSource == null) return encoder.empty;
        Scratch sc = SCRATCH.get();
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
        if (gridMax < minY && seaLevel <= minY) return encoder.empty;

        int[] heights = sc.heights256;
        int[] surface = sc.surface256;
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

        int surfQuartY = Math.max(minY, Math.min(maxY, (minSurfaceY + maxSurfaceY) >> 1)) >> 2;
        Holder<Biome>[] biomes4x4 = sc.biomes4x4;
        for (int qz = 0; qz < 4; qz++) {
            int row = qz << 2;
            for (int qx = 0; qx < 4; qx++) {
                biomes4x4[row | qx] = noiseBiomeSource.getNoiseBiome((cx << 2) + qx, surfQuartY, (cz << 2) + qz);
            }
        }
        PalettedContainer<Holder<Biome>> sharedBiomes = buildProjectedBiomeContainer(biomes4x4);

        int firstActiveSec = Math.max(0, (Math.max(minY, minTerrainY - 2) >> 4) - minSectionY);
        int lastActiveSec = Math.min(sectionCount - 1, (Math.max(maxSurfaceY - 1, minY) >> 4) - minSectionY);
        SkyChunkEncoder.Snapshot snap = new SkyChunkEncoder.Snapshot(sectionCount);
        snap.fastSection = solidStoneSection;
        snap.fastSectionBytes = solidStoneBytes;
        for (int i = 0; i < firstActiveSec; i++) {
            snap.sections[i] = solidStoneSection;
        }

        BlockState rock = model.defaultBlock();
        BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        BlockState sand = Blocks.SAND.defaultBlockState();
        BlockState fluid = model.defaultFluid();
        for (int si = firstActiveSec; si <= lastActiveSec; si++) {
            int secBottom = (minSectionY + si) << 4;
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
            if (!sec.hasOnlyAir()) snap.sections[si] = sec;
        }

        snap.heights.put(Heightmap.Types.WORLD_SURFACE, packHeightmap(surface));
        if (model.hasSky()) {
            fillSyntheticSkyLightFromArray(snap, surface, minSurfaceY, maxSurfaceY, snap.sections);
        }
        return encoder.packSynthetic(cx, cz, snap);
    }

    private void fillSyntheticSkyLightFromArray(
        SkyChunkEncoder.Snapshot snap,
        int[] surface,
        int minSurfaceY,
        int maxSurfaceY,
        LevelChunkSection[] sections
    ) {
        fillSyntheticSkyLightFromArray(snap, surface, minSurfaceY, maxSurfaceY, sections, null);
    }

    private void fillSyntheticSkyLightFromArray(
        SkyChunkEncoder.Snapshot snap,
        int[] surface,
        int minSurfaceY,
        int maxSurfaceY,
        LevelChunkSection[] sections,
        Scratch pool
    ) {
        snap.sky[sectionCount + 1] = FULL_SKY_LIGHT;
        int waterLightFloor = Math.max(minY, minSurfaceY - 15);

        for (int i = 0; i < sectionCount; i++) {
            int secBottom = (minSectionY + i) << 4;
            int secTop = secBottom + 15;
            if (secBottom >= maxSurfaceY) {
                snap.sky[i + 1] = FULL_SKY_LIGHT;
            } else if (secTop < waterLightFloor) {
                snap.sky[i + 1] = null;
            } else {
                LevelChunkSection sec = sections[i];
                boolean sectionHasWater = sec != null && sec != solidStoneSection && !sec.hasOnlyAir()
                    && sec.getStates().maybeHas(IS_WATER);
                if (secTop < minSurfaceY && !sectionHasWater) {
                    snap.sky[i + 1] = null;
                    continue;
                }
                int fullAirStartY = Math.min(16, Math.max(0, maxSurfaceY - secBottom));
                DataLayer layer = null;
                if (fullAirStartY < 16) {
                    int split = fullAirStartY << 7;
                    layer = pool != null ? pool.borrowSkyLayer(i, sectionCount, split) : new DataLayer();
                    Arrays.fill(layer.getData(), split, 2048, (byte) 0xFF);
                }
                if (!sectionHasWater) {
                    for (int z = 0; z < 16; z++) {
                        int row = z << 4;
                        for (int x = 0; x < 16; x++) {
                            int localStart = surface[row | x] - secBottom;
                            if (localStart < 0) localStart = 0;
                            if (localStart < fullAirStartY) {
                                if (layer == null) layer = pool != null ? pool.borrowSkyLayer(i, sectionCount, 2048) : new DataLayer();
                                for (int ly = localStart; ly < fullAirStartY; ly++) {
                                    layer.set(x, ly, z, 15);
                                }
                            }
                        }
                    }
                } else {
                    boolean pureWater = !sec.getStates().maybeHas(NOT_WATER);
                    for (int z = 0; z < 16; z++) {
                        int row = z << 4;
                        for (int x = 0; x < 16; x++) {
                            int sy = surface[row | x];
                            int localStart = sy - secBottom;
                            if (localStart < 0) localStart = 0;
                            if (localStart < fullAirStartY) {
                                if (layer == null) layer = pool != null ? pool.borrowSkyLayer(i, sectionCount, 2048) : new DataLayer();
                                for (int ly = localStart; ly < fullAirStartY; ly++) {
                                    layer.set(x, ly, z, 15);
                                }
                            }
                            if (localStart > 0) {
                                int topLocal = Math.min(15, localStart - 1);
                                int depthAtTop = (sy - 1) - (secBottom + topLocal);
                                if (depthAtTop >= 0 && depthAtTop < 14
                                    && (pureWater || sec.getBlockState(x, topLocal, z).getBlock() == Blocks.WATER)) {
                                    if (layer == null) layer = pool != null ? pool.borrowSkyLayer(i, sectionCount, 2048) : new DataLayer();
                                    for (int ly = topLocal; ly >= 0; ly--) {
                                        int light = 14 - ((sy - 1) - (secBottom + ly));
                                        if (light <= 0 || (!pureWater && sec.getBlockState(x, ly, z).getBlock() != Blocks.WATER)) break;
                                        layer.set(x, ly, z, light);
                                    }
                                }
                            }
                        }
                    }
                }
                snap.sky[i + 1] = layer;
            }
        }
    }

    /**
     * Local + cross-chunk block-light diffusion: seeds self-luminous blocks inside this chunk,
     * then pulls cross-chunk boundary halos from real loaded neighbors (via Starlight's lock-free
     * {@code SWMRNibbleArray#getVisible}) and synthetic neighbors in {@link ChunkBorderIndex}.
     */
    private void fillSyntheticBlockLight(int cx, int cz, SkyChunkEncoder.Snapshot snap, int[] queue, Scratch pool) {
        LevelChunkSection[] sections = snap.sections;
        int tail = 0;
        int maxQ = queue.length;

        for (int si = 0; si < sectionCount; si++) {
            LevelChunkSection sec = sections[si];
            if (sec == null || sec == solidStoneSection || sec.hasOnlyAir()) continue;
            var states = sec.getStates();
            if (!states.maybeHas(LIGHT_EMITTER)) continue;

            // Starlight-style full-emit shortcut (e.g. solid Nether lava sea section):
            // fill all 2048 bytes with 0xFF and only seed exposed top/bottom boundary faces.
            if (!states.maybeHas(NON_FULL_LIGHT)) {
                DataLayer layer = snap.block[si + 1];
                if (layer == null) {
                    layer = pool != null ? pool.borrowBlockLayer(si, sectionCount) : new DataLayer();
                    snap.block[si + 1] = layer;
                }
                Arrays.fill(layer.getData(), (byte) 0xFF);
                if (si + 1 < sectionCount) {
                    for (int z = 0; z < 16 && tail < maxQ; z++) {
                        for (int x = 0; x < 16 && tail < maxQ; x++) {
                            if (canReceiveLightFrom(sections, si + 1, x, 0, z, 14)) {
                                queue[tail++] = (DIR_NEG_Y << 22) | (15 << 18) | (si << 12) | (15 << 8) | (z << 4) | x;
                            }
                        }
                    }
                }
                if (si > 0) {
                    for (int z = 0; z < 16 && tail < maxQ; z++) {
                        for (int x = 0; x < 16 && tail < maxQ; x++) {
                            if (canReceiveLightFrom(sections, si - 1, x, 15, z, 14)) {
                                queue[tail++] = (DIR_POS_Y << 22) | (15 << 18) | (si << 12) | (z << 4) | x;
                            }
                        }
                    }
                }
                continue;
            }

            DataLayer layer = snap.block[si + 1];
            for (int ly = 0; ly < 16; ly++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int emit = sec.getBlockState(x, ly, z).getLightEmission();
                        if (emit <= 0) continue;
                        if (layer == null) {
                            layer = pool != null ? pool.borrowBlockLayer(si, sectionCount) : new DataLayer();
                            snap.block[si + 1] = layer;
                        }
                        if (emit > layer.get(x, ly, z)) {
                            layer.set(x, ly, z, emit);
                            if (emit > 1 && tail < maxQ && hasDarkerTransparentNeighbor(sections, si, x, ly, z, emit)) {
                                queue[tail++] = (DIR_NONE << 22) | (emit << 18) | (si << 12) | (ly << 8) | (z << 4) | x;
                            }
                        }
                    }
                }
            }
        }

        // Pull cross-chunk block-light halos from real (Starlight SWMRNibbleArray) and synthetic neighbors.
        tail = borderIndex.seedBlockLightFromNeighbors(
            level, model, cx, cz, snap, solidStoneSection, sectionCount, queue, tail, maxQ
        );

        if (tail > 0) {
            runBlockLightBfs(snap, sections, queue, tail, maxQ, pool);
        }
    }

    private void runBlockLightBfs(
        SkyChunkEncoder.Snapshot snap, LevelChunkSection[] sections, int[] queue, int tail, int maxQ, Scratch pool
    ) {
        int head = 0;
        while (head < tail) {
            int entry = queue[head++];
            int skipDir = (entry >>> 22) & 7;
            int nextLevel = ((entry >>> 18) & 15) - 1;
            if (nextLevel <= 0) continue;
            int si = (entry >>> 12) & 63;
            int ly = (entry >>> 8) & 15;
            int z = (entry >>> 4) & 15;
            int x = entry & 15;

            if (skipDir != DIR_NEG_X && x > 0)
                tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x - 1, ly, z, nextLevel, DIR_POS_X);
            if (skipDir != DIR_POS_X && x < 15)
                tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x + 1, ly, z, nextLevel, DIR_NEG_X);
            if (skipDir != DIR_NEG_Z && z > 0)
                tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x, ly, z - 1, nextLevel, DIR_POS_Z);
            if (skipDir != DIR_POS_Z && z < 15)
                tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x, ly, z + 1, nextLevel, DIR_NEG_Z);
            if (skipDir != DIR_NEG_Y) {
                if (ly > 0) tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x, ly - 1, z, nextLevel, DIR_POS_Y);
                else if (si > 0) tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si - 1, x, 15, z, nextLevel, DIR_POS_Y);
            }
            if (skipDir != DIR_POS_Y) {
                if (ly < 15) tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x, ly + 1, z, nextLevel, DIR_NEG_Y);
                else if (si + 1 < sectionCount) tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si + 1, x, 0, z, nextLevel, DIR_NEG_Y);
            }
        }
    }

    private boolean canReceiveLightFrom(LevelChunkSection[] sections, int si, int x, int ly, int z, int nextLevel) {
        LevelChunkSection sec = sections[si];
        if (sec == solidStoneSection) return false;
        if (sec == null || sec.hasOnlyAir()) return true;
        BlockState st = sec.getBlockState(x, ly, z);
        if (st.isAir()) return true;
        return !st.canOcclude() && st.getLightEmission() < nextLevel;
    }

    private boolean hasDarkerTransparentNeighbor(LevelChunkSection[] sections, int si, int x, int ly, int z, int emit) {
        int next = emit - 1;
        // Check upward first: Nether lava seas expose upward to air on the first check.
        if (ly < 15) {
            if (canReceiveLightFrom(sections, si, x, ly + 1, z, next)) return true;
        } else if (si + 1 < sectionCount && canReceiveLightFrom(sections, si + 1, x, 0, z, next)) {
            return true;
        }
        if (ly > 0) {
            if (canReceiveLightFrom(sections, si, x, ly - 1, z, next)) return true;
        } else if (si > 0 && canReceiveLightFrom(sections, si - 1, x, 15, z, next)) {
            return true;
        }
        if (x > 0 && canReceiveLightFrom(sections, si, x - 1, ly, z, next)) return true;
        if (x < 15 && canReceiveLightFrom(sections, si, x + 1, ly, z, next)) return true;
        if (z > 0 && canReceiveLightFrom(sections, si, x, ly, z - 1, next)) return true;
        return z < 15 && canReceiveLightFrom(sections, si, x, ly, z + 1, next);
    }

    private int trySpreadBlockLight(
        SkyChunkEncoder.Snapshot snap,
        LevelChunkSection[] sections,
        int[] queue, int tail, int maxQ, Scratch pool,
        int si, int x, int ly, int z, int nextLevel, int skipDir
    ) {
        LevelChunkSection sec = sections[si];
        if (sec == solidStoneSection) return tail;
        if (sec != null && !sec.hasOnlyAir()) {
            BlockState st = sec.getBlockState(x, ly, z);
            if (!st.isAir() && st.canOcclude()) return tail;
        }
        DataLayer layer = snap.block[si + 1];
        if (layer == null) {
            layer = pool != null ? pool.borrowBlockLayer(si, sectionCount) : new DataLayer();
            snap.block[si + 1] = layer;
        } else if (layer.get(x, ly, z) >= nextLevel) {
            return tail;
        }
        layer.set(x, ly, z, nextLevel);
        if (nextLevel > 1 && tail < maxQ) {
            queue[tail++] = (skipDir << 22) | (nextLevel << 18) | (si << 12) | (ly << 8) | (z << 4) | x;
        }
        return tail;
    }

    private ChunkFrame.EmptyTemplate buildFlatWireTemplate(FlatLevelSource flat, List<BlockState> layers, int topNonAir) {
        ProtoChunk proto = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, level, containerFactory, null);
        Holder<Biome> biome = flat.settings().getBiome();
        LevelChunkSection[] sections = proto.getSections();
        for (int si = 0; si < sectionCount; si++) {
            sections[si] = new LevelChunkSection(
                containerFactory.createForBlockStates(),
                new PalettedContainer<>(biome, containerFactory.biomeStrategy())
            );
        }
        int limit = Math.min(topNonAir + 1, level.getHeight());
        for (int offset = 0; offset < limit; offset++) {
            BlockState state = layers.get(offset);
            if (state == null || state.isAir()) continue;
            int y = minY + offset;
            int si = (y >> 4) - minSectionY;
            int ly = y & 15;
            LevelChunkSection sec = sections[si];
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sec.setBlockState(x, ly, z, state, false);
                }
            }
        }
        LevelChunkSection[] outSections = new LevelChunkSection[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            if (!sections[i].hasOnlyAir()) outSections[i] = sections[i];
        }
        Heightmap.primeHeightmaps(proto, Set.of(Heightmap.Types.WORLD_SURFACE));
        Heightmap ws = proto.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);
        int[] surface = new int[256];
        int minS = Integer.MAX_VALUE, maxS = Integer.MIN_VALUE;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int sy = ws.getFirstAvailable(x, z);
                surface[(z << 4) | x] = sy;
                if (sy < minS) minS = sy;
                if (sy > maxS) maxS = sy;
            }
        }
        SkyChunkEncoder.Snapshot tmp = new SkyChunkEncoder.Snapshot(sectionCount);
        if (model.hasSky()) {
            fillSyntheticSkyLightFromArray(tmp, surface, minS, maxS, outSections);
        }
        System.arraycopy(outSections, 0, tmp.sections, 0, sectionCount);
        tmp.heights.put(Heightmap.Types.WORLD_SURFACE, ws.getRawData().clone());
        return encoder.compileSyntheticTemplate(tmp);
    }
}
