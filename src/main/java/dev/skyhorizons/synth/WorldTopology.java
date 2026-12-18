package dev.skyhorizons.synth;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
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

/**
 * Zero-hardcode self-calibrating dimension topology model (renamed from {@code WorldModel}).
 * Combines static metadata introspection and live loaded-chunk calibration.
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

    private volatile boolean hasSolidFloor;
    private volatile boolean hasHighAltitudeTerrain;

    private WorldTopology(
        boolean hasSky, boolean hasCeiling, int minY, int worldHeight, int activeTopY, int seaLevel,
        BlockState defaultBlock, BlockState defaultFluid, Holder<Biome> fallbackBiome,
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
        this.hasSolidFloor = hasSolidFloor;
        this.hasHighAltitudeTerrain = hasHighAltitudeTerrain;
    }

    public static WorldTopology introspect(ServerLevel level, ChunkGenerator generator) {
        DimensionType dimType = level.dimensionType();
        boolean hasSky = dimType.hasSkyLight();
        boolean hasCeiling = dimType.hasCeiling();
        int minY = level.getMinY();
        int worldHeight = level.getHeight();
        int logicalHeight = dimType.logicalHeight();
        int seaLevel = generator.getSeaLevel();
        BlockState defaultBlock = Blocks.STONE.defaultBlockState();
        BlockState defaultFluid = Blocks.WATER.defaultBlockState();
        boolean hasSolidFloor = hasCeiling || seaLevel > minY;

        if (generator instanceof NoiseBasedChunkGenerator nbcg) {
            NoiseGeneratorSettings settings = nbcg.generatorSettings().value();
            defaultBlock = settings.defaultBlock();
            defaultFluid = settings.defaultFluid();
            seaLevel = settings.seaLevel();
            // Dimensions with air fluid or seaLevel <= minY (e.g. End / floating islands) have no solid floor.
            hasSolidFloor = hasCeiling || (seaLevel > minY && !defaultFluid.isAir());
        }

        int activeTopY = minY + worldHeight;
        if (hasCeiling) {
            activeTopY = Math.min(minY + worldHeight, minY + logicalHeight);
        } else if (!hasSolidFloor && worldHeight > 128) {
            activeTopY = minY + 128;
        }

        Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        Holder<Biome> fallbackBiome = resolveFallbackBiome(biomeRegistry, generator);
        return new WorldTopology(hasSky, hasCeiling, minY, worldHeight, activeTopY, seaLevel,
            defaultBlock, defaultFluid, fallbackBiome, hasSolidFloor, false);
    }

    private static Holder<Biome> resolveFallbackBiome(Registry<Biome> biomeRegistry, ChunkGenerator generator) {
        try {
            var possible = generator.getBiomeSource().possibleBiomes();
            if (!possible.isEmpty()) return possible.iterator().next();
        } catch (Error e) { throw e; } catch (Throwable ignored) {}
        return biomeRegistry.listElements().findFirst().orElseThrow();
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
    public boolean hasSolidFloor() { return hasSolidFloor; }
    public boolean hasHighAltitudeTerrain() { return hasHighAltitudeTerrain; }
    public boolean supportsSurfaceBand() { return hasSky && !hasCeiling && hasSolidFloor; }
    public boolean supportsUndergroundHints() { return hasSky && !hasCeiling && hasSolidFloor; }
    public boolean allowVoidFastPath() { return !hasSolidFloor && !hasCeiling; }
    public boolean primeDecorHeightmaps() { return !hasCeiling; }
}
