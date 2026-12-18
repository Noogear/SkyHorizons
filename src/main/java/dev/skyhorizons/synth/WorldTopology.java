package dev.skyhorizons.synth;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

import net.minecraft.core.Registry;
import java.lang.invoke.MethodHandle;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Zero-hardcode self-calibrating dimension topology model (renamed from {@code WorldModel}).
 * Combines static metadata introspection, startup density probing, and live loaded-chunk calibration.
 */
public final class WorldTopology {
    private final boolean hasSky;
    private final boolean hasCeiling;
    private final int minY;
    private final int worldHeight;
    private final int activeTopY;
    private final int seaLevel;
    private final BlockState defaultBlock;
    private final BlockState defaultFluid;
    private final Holder<Biome> fallbackBiome;
    private final Set<Biome> frozenBiomes;

    private volatile boolean hasSolidFloor;
    private volatile boolean hasHighAltitudeTerrain;

    private WorldTopology(
        boolean hasSky, boolean hasCeiling, int minY, int worldHeight, int activeTopY, int seaLevel,
        BlockState defaultBlock, BlockState defaultFluid, Holder<Biome> fallbackBiome, Set<Biome> frozenBiomes,
        boolean hasSolidFloor, boolean hasHighAltitudeTerrain
    ) {
        this.hasSky = hasSky;
        this.hasCeiling = hasCeiling;
        this.minY = minY;
        this.worldHeight = worldHeight;
        this.activeTopY = activeTopY;
        this.seaLevel = seaLevel;
        this.defaultBlock = defaultBlock;
        this.defaultFluid = defaultFluid;
        this.fallbackBiome = fallbackBiome;
        this.frozenBiomes = frozenBiomes;
        this.hasSolidFloor = hasSolidFloor;
        this.hasHighAltitudeTerrain = hasHighAltitudeTerrain;
    }

    public static WorldTopology introspect(ServerLevel level, ChunkGenerator generator, RandomState randomState) {
        DimensionType dimType = level.dimensionType();
        boolean hasSky = dimType.hasSkyLight();
        boolean hasCeiling = dimType.hasCeiling();
        int minY = level.getMinY();
        int worldHeight = level.getHeight();
        int logicalHeight = dimType.logicalHeight();
        int activeTopY = hasCeiling ? Math.min(minY + worldHeight, minY + logicalHeight) : (minY + worldHeight);
        int seaLevel = generator.getSeaLevel();
        BlockState defaultBlock = Blocks.STONE.defaultBlockState();
        BlockState defaultFluid = Blocks.WATER.defaultBlockState();
        boolean hasSolidFloor = true;

        if (generator instanceof NoiseBasedChunkGenerator nbcg) {
            NoiseGeneratorSettings settings = nbcg.generatorSettings().value();
            defaultBlock = settings.defaultBlock();
            defaultFluid = settings.defaultFluid();
            seaLevel = settings.seaLevel();
            // Dimensions with air fluid & seaLevel <= minY (e.g. End / floating islands) have no solid floor.
            hasSolidFloor = !defaultFluid.isAir() || seaLevel > minY || hasCeiling;
        }

        Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        Holder<Biome> fallbackBiome = resolveFallbackBiome(biomeRegistry, generator);
        Set<Biome> frozenBiomes = buildFrozenBiomeSet(biomeRegistry);
        boolean highAlt = !hasCeiling && hasSolidFloor && probeHighAltitudeTerrain(randomState, seaLevel, activeTopY);
        return new WorldTopology(hasSky, hasCeiling, minY, worldHeight, activeTopY, seaLevel,
            defaultBlock, defaultFluid, fallbackBiome, frozenBiomes, hasSolidFloor, highAlt);
    }

    private static Holder<Biome> resolveFallbackBiome(Registry<Biome> biomeRegistry, ChunkGenerator generator) {
        try {
            var possible = generator.getBiomeSource().possibleBiomes();
            if (!possible.isEmpty()) return possible.iterator().next();
        } catch (Throwable ignored) {}
        return biomeRegistry.listElements().findFirst().orElseThrow();
    }

    private static boolean probeHighAltitudeTerrain(RandomState randomState, int seaLevel, int activeTopY) {
        if (randomState == null || activeTopY < seaLevel + 96) return false;
        try {
            var lookup = MethodHandles.publicLookup();
            Class<?> routerCls = Class.forName("net.minecraft.world.level.levelgen.NoiseRouter");
            Class<?> dfCls = Class.forName("net.minecraft.world.level.levelgen.DensityFunction");
            Class<?> ctxIface = Class.forName("net.minecraft.world.level.levelgen.DensityFunction$FunctionContext");
            Class<?> singleCtx = Class.forName("net.minecraft.world.level.levelgen.DensityFunction$SinglePointContext");
            Object router = lookup.findVirtual(RandomState.class, "router", MethodType.methodType(routerCls)).invoke(randomState);
            Object finalDensity = lookup.findVirtual(routerCls, "finalDensity", MethodType.methodType(dfCls)).invoke(router);
            MethodHandle ctxCtor = lookup.findConstructor(singleCtx, MethodType.methodType(void.class, int.class, int.class, int.class));
            MethodHandle compute = lookup.findVirtual(dfCls, "compute", MethodType.methodType(double.class, ctxIface)).bindTo(finalDensity);
            int probeY = Math.min(activeTopY - 24, seaLevel + 112);
            int solidHits = 0;
            for (int gx = 0; gx < 4; gx++) {
                for (int gz = 0; gz < 4; gz++) {
                    int bx = (gx - 2) * 128 + 32;
                    int bz = (gz - 2) * 128 + 32;
                    double d = (double) compute.invoke(ctxCtor.invoke(bx, probeY, bz));
                    if (d > 0.0) solidHits++;
                }
            }
            return solidHits >= 3;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Online self-calibration from real loaded chunks to adapt rare custom datapack dimensions. */
    public void observeLoadedChunk(LevelChunk chunk) {
        if (chunk == null) return;
        LevelChunkSection[] sections = chunk.getSections();
        if (sections.length == 0) return;
        if (hasSolidFloor && sections[0] != null && sections[0].hasOnlyAir()) {
            boolean anyAbove = false;
            for (int i = 1; i < sections.length; i++) {
                if (sections[i] != null && !sections[i].hasOnlyAir()) { anyAbove = true; break; }
            }
            if (anyAbove) hasSolidFloor = false;
        }
        if (!hasCeiling && !hasHighAltitudeTerrain) {
            int highSecIdx = ((seaLevel + 128) >> 4) - (minY >> 4);
            int midSecIdx = ((seaLevel + 48) >> 4) - (minY >> 4);
            if (highSecIdx > midSecIdx && highSecIdx < sections.length && midSecIdx >= 0) {
                LevelChunkSection mid = sections[midSecIdx];
                LevelChunkSection high = sections[highSecIdx];
                if ((mid == null || mid.hasOnlyAir()) && high != null && !high.hasOnlyAir()) {
                    hasHighAltitudeTerrain = true;
                }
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
    public BlockState belowBandFiller() { return hasSolidFloor ? defaultBlock : Blocks.AIR.defaultBlockState(); }
    public Holder<Biome> fallbackBiome() { return fallbackBiome; }
    public Set<Biome> frozenBiomes() { return frozenBiomes; }

    private static Set<Biome> buildFrozenBiomeSet(Registry<Biome> registry) {
        Set<Biome> set = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var entry : registry.entrySet()) {
            if (entry.getKey().identifier().getPath().contains("frozen")) set.add(entry.getValue());
        }
        return set;
    }
    public boolean hasSolidFloor() { return hasSolidFloor; }
    public boolean hasHighAltitudeTerrain() { return hasHighAltitudeTerrain; }
    public boolean supportsSurfaceBand() { return hasSky && !hasCeiling && !hasHighAltitudeTerrain; }
    public boolean supportsUndergroundHints() { return hasSky && !hasCeiling && hasSolidFloor; }
    public boolean allowDeepFluidTemplate() { return hasSky && !hasCeiling && hasSolidFloor && !defaultFluid.isAir(); }
    public boolean allowVoidFastPath() { return !hasSolidFloor && !hasCeiling; }
    public boolean primeDecorHeightmaps() { return !hasCeiling; }
}
