package dev.skyhorizons.chunk.synth;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Predicate;

/**
 * Data-driven physical topology model of a {@link ServerLevel}, derived directly from
 * {@link DimensionType}, {@link NoiseGeneratorSettings}, and a fast startup/online 3D density probe.
 *
 * <p>Eliminates all hardcoded {@code World.Environment} and dimension-name switches: automatically
 * adapts to Overworld, Nether, End, floating islands (Aether), sealed caverns (Deeper and Darker),
 * and hybrid land-plus-floating-island datapack dimensions.
 */
public final class WorldModel {
    private static final Predicate<BlockState> IS_AIR = BlockState::isAir;

    private final boolean hasSky;
    private final boolean hasCeiling;
    private final int minY;
    private final int worldHeight;
    private final int activeTopY;
    private final int seaLevel;
    private final BlockState defaultBlock;
    private final BlockState defaultFluid;
    private final BlockState belowBandFiller;
    private final Holder<Biome> fallbackBiome;
    private final boolean hasSolidFloor;
    private final boolean allowDeepFluidTemplate;
    private final boolean allowVoidFastPath;
    private volatile boolean hasHighAltitudeTerrain;
    private volatile int onlineSamples;

    private WorldModel(
        boolean hasSky,
        boolean hasCeiling,
        int minY,
        int worldHeight,
        int activeTopY,
        int seaLevel,
        BlockState defaultBlock,
        BlockState defaultFluid,
        Holder<Biome> fallbackBiome,
        boolean hasSolidFloor,
        boolean hasHighAltitudeTerrain
    ) {
        this.hasSky = hasSky;
        this.hasCeiling = hasCeiling;
        this.minY = minY;
        this.worldHeight = worldHeight;
        this.activeTopY = activeTopY;
        this.seaLevel = seaLevel;
        this.defaultBlock = defaultBlock;
        this.defaultFluid = defaultFluid;
        this.belowBandFiller = hasSolidFloor ? defaultBlock : Blocks.AIR.defaultBlockState();
        this.fallbackBiome = fallbackBiome;
        this.hasSolidFloor = hasSolidFloor;
        this.hasHighAltitudeTerrain = hasHighAltitudeTerrain;
        this.allowDeepFluidTemplate = hasSky && !hasCeiling && hasSolidFloor
            && defaultFluid.getBlock() == Blocks.WATER && !hasHighAltitudeTerrain;
        this.allowVoidFastPath = !hasCeiling && !hasSolidFloor;
    }

    static WorldModel introspect(ServerLevel level, ChunkGenerator generator, RandomState randomState) {
        DimensionType dt = level.dimensionType();
        boolean hasSky = dt.hasSkyLight();
        boolean hasCeiling = dt.hasCeiling();
        int minY = level.getMinY();
        int worldHeight = level.getHeight();
        int worldTop = minY + worldHeight;

        BlockState defaultBlock = (hasCeiling && !hasSky)
            ? Blocks.NETHERRACK.defaultBlockState()
            : Blocks.STONE.defaultBlockState();
        BlockState defaultFluid = Blocks.WATER.defaultBlockState();
        int seaLevel = generator.getSeaLevel();
        boolean hasSolidFloor = hasCeiling || seaLevel > minY;

        if (generator instanceof NoiseBasedChunkGenerator nbcg) {
            try {
                NoiseGeneratorSettings settings = nbcg.generatorSettings().value();
                if (settings.defaultBlock() != null && !settings.defaultBlock().isAir()) {
                    defaultBlock = settings.defaultBlock();
                }
                if (settings.defaultFluid() != null) {
                    defaultFluid = settings.defaultFluid();
                }
                seaLevel = settings.seaLevel();
                hasSolidFloor = hasCeiling || (seaLevel > minY && !defaultFluid.isAir());
            } catch (Throwable ignored) {}
        }

        int activeTopY = worldTop;
        if (hasCeiling) {
            int logical = dt.logicalHeight();
            if (logical > 0 && logical < worldHeight) {
                activeTopY = minY + logical;
            }
        } else if (!hasSolidFloor && worldHeight > 128) {
            // Void-bottom floating island dimensions (e.g. End): keep 128-block primary noise band;
            // taller structures spill lazily into IsolatedChunkGenLevel.extraTopSections.
            activeTopY = minY + 128;
        }

        Holder<Biome> fallbackBiome = resolveFallbackBiome(level, generator);
        boolean hasHighAltitude = !hasCeiling && hasSolidFloor
            && probeHighAltitudeTerrain(randomState, seaLevel, activeTopY);

        return new WorldModel(
            hasSky, hasCeiling, minY, worldHeight, activeTopY, seaLevel,
            defaultBlock, defaultFluid, fallbackBiome, hasSolidFloor, hasHighAltitude
        );
    }

    private static Holder<Biome> resolveFallbackBiome(ServerLevel level, ChunkGenerator generator) {
        try {
            var possible = generator.getBiomeSource().possibleBiomes();
            if (possible != null && !possible.isEmpty()) {
                return possible.iterator().next();
            }
        } catch (Throwable ignored) {}
        Registry<Biome> reg = level.registryAccess().lookupOrThrow(Registries.BIOME);
        return reg.getOrThrow(Biomes.PLAINS);
    }

    /**
     * One-time startup probe (< 1 ms) against {@code NoiseRouter.finalDensity()} at high altitudes
     * above sea level to detect custom floating-island / skyland hybrid dimensions automatically.
     */
    private static boolean probeHighAltitudeTerrain(RandomState randomState, int seaLevel, int activeTopY) {
        if (randomState == null || activeTopY - seaLevel < 96) return false;
        try {
            var lookup = MethodHandles.publicLookup();
            MethodHandle routerMh = lookup.findVirtual(RandomState.class, "router",
                MethodType.methodType(Class.forName("net.minecraft.world.level.levelgen.NoiseRouter")));
            Object router = routerMh.invoke(randomState);
            Class<?> dfClass = Class.forName("net.minecraft.world.level.levelgen.DensityFunction");
            MethodHandle finalMh = lookup.findVirtual(router.getClass(), "finalDensity", MethodType.methodType(dfClass));
            Object finalFn = finalMh.invoke(router);
            Class<?> ctxIface = Class.forName("net.minecraft.world.level.levelgen.DensityFunction$FunctionContext");
            Class<?> singleCtx = Class.forName("net.minecraft.world.level.levelgen.DensityFunction$SinglePointContext");
            MethodHandle ctxCtor = lookup.findConstructor(singleCtx, MethodType.methodType(void.class, int.class, int.class, int.class));
            MethodHandle computeMh = lookup.findVirtual(dfClass, "compute", MethodType.methodType(double.class, ctxIface));

            int yHigh1 = Math.min(activeTopY - 16, seaLevel + 96);
            int yHigh2 = Math.min(activeTopY - 8, seaLevel + 144);
            int[] ys = {yHigh1, yHigh2};
            // Sample 8 spread coordinates; positive density well above normal mountain peaks indicates floating islands.
            int[][] coords = {{0, 0}, {512, 0}, {-512, 512}, {1024, -512}, {-1024, -1024}, {256, 768}, {-768, 256}, {1536, 1536}};
            int hits = 0;
            for (int[] c : coords) {
                for (int y : ys) {
                    Object ctx = ctxCtor.invoke(c[0], y, c[1]);
                    double d = (double) computeMh.invoke(finalFn, ctx);
                    if (d > 0.15) {
                        if (++hits >= 2) return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Online self-calibration from real loaded chunks: if a loaded chunk in an open-surface world
     * exhibits a large open air gap (>= 2 full air sections) beneath solid high-altitude terrain,
     * automatically enables high-altitude band retention for future synthetic chunks.
     */
    public void observeLoadedChunk(LevelChunk chunk) {
        if (hasCeiling || !hasSolidFloor || hasHighAltitudeTerrain || onlineSamples >= 24) return;
        onlineSamples++;
        LevelChunkSection[] sections = chunk.getSections();
        int topSolid = -1;
        for (int i = sections.length - 1; i >= 0; i--) {
            if (sections[i] != null && !sections[i].hasOnlyAir()) {
                topSolid = i;
                break;
            }
        }
        if (topSolid < 4) return;
        int airGapSections = 0;
        for (int i = topSolid - 1; i >= 1; i--) {
            LevelChunkSection s = sections[i];
            if (s == null || s.hasOnlyAir()) {
                if (++airGapSections >= 2) {
                    hasHighAltitudeTerrain = true;
                    return;
                }
            } else if (!s.getStates().maybeHas(IS_AIR)) {
                return;
            }
        }
    }

    public boolean hasSky() { return hasSky; }
    public boolean hasCeiling() { return hasCeiling; }
    public int minY() { return minY; }
    public int worldHeight() { return worldHeight; }
    public int activeTopY() { return activeTopY; }
    public int seaLevel() { return seaLevel; }
    public BlockState defaultBlock() { return defaultBlock; }
    public BlockState defaultFluid() { return defaultFluid; }
    public BlockState belowBandFiller() { return belowBandFiller; }
    public Holder<Biome> fallbackBiome() { return fallbackBiome; }
    public boolean hasSolidFloor() { return hasSolidFloor; }
    public boolean hasHighAltitudeTerrain() { return hasHighAltitudeTerrain; }
    public boolean supportsSurfaceBand() { return hasSky && !hasCeiling && hasSolidFloor; }
    public boolean supportsUndergroundHints() { return hasSky && !hasCeiling && hasSolidFloor; }
    public boolean allowDeepFluidTemplate() { return allowDeepFluidTemplate && !hasHighAltitudeTerrain; }
    public boolean allowVoidFastPath() { return allowVoidFastPath; }
    public boolean primeDecorHeightmaps() { return hasSky && !hasCeiling; }
}
