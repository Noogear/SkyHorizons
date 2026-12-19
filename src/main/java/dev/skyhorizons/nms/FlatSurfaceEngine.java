package dev.skyhorizons.nms;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Version-specific generic surface coating engine operating directly over {@code FlatChunkCompiler}'s
 * flat {@code byte[] mat} grid (zero {@code ProtoChunk}, zero {@code NoiseChunk}).
 *
 * <p>On MC 26.3+, powered by per-biome compile-time {@code MaterialRule} AST partial evaluation
 * (stripping underground {@code OreVeinRule}s and dead biome branches) plus Moonrise's
 * {@code ThreadLocalFixedDensityBufferCache} and {@code ThreadLocalDensityBufferArena}.</p>
 */
public interface FlatSurfaceEngine {
    /** Resolves a canonicalized {@link BlockState} into the chunk's local {@code byte} material ID. */
    @FunctionalInterface
    interface MaterialInterner {
        byte intern(BlockState rawState);
    }

    /** Immutable per-biome compiled surface handle cached across all chunks in a world. */
    interface BiomeHandle {
        boolean supported();
        boolean hasSurfaceWork();
    }

    /** Resolves and caches the pruned surface handle for {@code biome}. */
    BiomeHandle resolveBiome(Holder<Biome> biome);

    /**
     * Paints the exposed surface band of a uniform-biome chunk directly into {@code mat} and returns
     * packed {@code (bareMinSurfaceY & 0xFFFFL) | ((bareMaxSurfaceY & 0xFFFFL) << 16) | ((minSolidTopY & 0xFFFFL) << 32)}.
     */
    long paintUniform(
        int cx, int cz, Holder<Biome> biome, BiomeHandle handle,
        byte[] mat, int[] surfaceY, int[] solidTopY, int[] occludeTopY,
        int bandMinY, int bandTopY, int seaLevel,
        MaterialInterner interner
    );

    /**
     * Paints the exposed surface band of a multi-biome chunk directly into {@code mat}.
     * {@code colBiomes16} and {@code colHandles16} are 4x4 quart grids indexed by {@code (qz << 2) | qx}.
     */
    long paintMultiBiome(
        int cx, int cz, Holder<Biome>[] colBiomes16, BiomeHandle[] colHandles16,
        byte[] mat, int[] surfaceY, int[] solidTopY, int[] occludeTopY,
        int bandMinY, int bandTopY, int seaLevel,
        MaterialInterner interner
    );
}
