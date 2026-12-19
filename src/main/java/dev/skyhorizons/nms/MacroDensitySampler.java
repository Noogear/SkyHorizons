package dev.skyhorizons.nms;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;

/**
 * Version-agnostic interface for 4x4 chunk (64x64 block) Macro-Tile coarse 3D density and
 * vectorized surface biome evaluation. Implemented on MC 26.3+ via AST-pruned
 * {@code DensityFunction} compilation and Moonrise's {@code ThreadLocalDensityBufferArena}.
 */
public interface MacroDensitySampler {
    /**
     * Immutable coarse 3D density grid + 16x16 surface biome grid covering a 4x4 chunk Macro-Tile
     * ({@code baseChunkX = tileX << 2}, {@code baseChunkZ = tileZ << 2}).
     *
     * <p>Coarse density layout matches MC 26.3 {@code DensityVolume.indexUnchecked}:
     * {@code iy + (ix + iz * sizeX) * sizeY} with {@code ix in [0..sizeX)}, {@code iz in [0..sizeZ)},
     * {@code iy in [0..sizeY)}, where {@code sizeX = sizeZ = 64 / cellSizeXz + 1} and
     * {@code sizeY = (bandMaxY - bandMinY) / cellSizeY + 1}.</p>
     */
    final class TileData {
        public final int tileX;
        public final int tileZ;
        public final int baseBlockX;
        public final int baseBlockZ;
        public final int cellSizeXz;
        public final int cellSizeY;
        public final int sizeX;
        public final int sizeY;
        public final int sizeZ;
        public final int bandMinY;
        public final int bandMaxY;
        public final float[] coarseDensity;
        /** 16-bit mask: bit {@code ((cz & 3) << 2) | (cx & 3)} is set iff that chunk clipped {@code bandMaxY}. */
        public final int chunkCeilingMask;
        public final int[] chunkMinEst;
        public final int[] chunkMaxEst;
        public final Holder<Biome>[] biomePalette;
        public final byte[] biomes16x16;

        public TileData(
            int tileX, int tileZ,
            int cellSizeXz, int cellSizeY,
            int sizeX, int sizeY, int sizeZ,
            int bandMinY, int bandMaxY,
            float[] coarseDensity,
            int chunkCeilingMask,
            int[] chunkMinEst, int[] chunkMaxEst,
            Holder<Biome>[] biomePalette,
            byte[] biomes16x16
        ) {
            this.tileX = tileX;
            this.tileZ = tileZ;
            this.baseBlockX = tileX << 6;
            this.baseBlockZ = tileZ << 6;
            this.cellSizeXz = cellSizeXz;
            this.cellSizeY = cellSizeY;
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.bandMinY = bandMinY;
            this.bandMaxY = bandMaxY;
            this.coarseDensity = coarseDensity;
            this.chunkCeilingMask = chunkCeilingMask;
            this.chunkMinEst = chunkMinEst;
            this.chunkMaxEst = chunkMaxEst;
            this.biomePalette = biomePalette;
            this.biomes16x16 = biomes16x16;
        }

        public boolean hitCeiling(int localIdx) {
            return (chunkCeilingMask & (1 << localIdx)) != 0;
        }

        public int densityIndex(int ix, int iy, int iz) {
            return iy + (ix + iz * sizeX) * sizeY;
        }

        public Holder<Biome> biomeAt(int qx16, int qz16) {
            return biomePalette[biomes16x16[(qz16 << 4) | qx16] & 0xFF];
        }

        public boolean isUniformBiome() {
            return biomePalette.length == 1;
        }

        public static int chunkLocalIndex(int cx, int cz) {
            return ((cz & 3) << 2) | (cx & 3);
        }
    }

    int cellSizeXz();

    int cellSizeY();

    boolean cavesPruned();

    TileData sampleMacroTile(
        int tileX, int tileZ, int worldMinY, int worldTopY, int seaLevel, boolean allowBandTightening
    );
}
