package dev.skyhorizons.nms.v26_3;

import ca.spottedleaf.moonrise.patches.chunk_gen.buffer_alloc.ThreadLocalDensityBufferArena;
import dev.skyhorizons.nms.MacroDensitySampler;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.SimpleDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Optional;

/**
 * MC 26.3 AST-pruned 4x4 chunk Macro-Tile density & vectorized biome engine.
 *
 * <p>Rewrites {@code NoiseRouter.finalDensity()} via {@link DfRewriteRule} to strip underground cave
 * noise ({@code noodle}, {@code entrances}, {@code underground} range-choice branch), {@code beardifier},
 * and empty {@code blend_density} wrappers while preserving inner {@link CacheFunction} identities so
 * {@code RandomState.getSampler(...)} shares 2D cache cells across {@code chunkSurfaceLevel},
 * {@code finalDensity}, and {@link Climate.Sampler} within a single Moonrise
 * {@link ThreadLocalDensityBufferArena}-backed {@link SamplerContext}.</p>
 */
final class HorizonDensity26_3 implements MacroDensitySampler {
    private static final float CAVE_SENTINEL = 64.0F;
    private static final int MAX_CEILING_EXTENSIONS = 2;

    private final RandomState randomState;
    private final BiomeSource biomeSource;
    private final DensitySampler coarseSampler;
    private final DensitySampler surfaceSampler;
    private final int cellSizeXz;
    private final int cellSizeY;
    private final boolean cavesPruned;

    private HorizonDensity26_3(
        RandomState randomState,
        BiomeSource biomeSource,
        DensitySampler coarseSampler,
        DensitySampler surfaceSampler,
        int cellSizeXz,
        int cellSizeY,
        boolean cavesPruned
    ) {
        this.randomState = randomState;
        this.biomeSource = biomeSource;
        this.coarseSampler = coarseSampler;
        this.surfaceSampler = surfaceSampler;
        this.cellSizeXz = cellSizeXz;
        this.cellSizeY = cellSizeY;
        this.cavesPruned = cavesPruned;
    }

    static MacroDensitySampler tryCreate(
        NoiseBasedChunkGenerator generator, RandomState randomState, boolean hasCeiling
    ) {
        if (generator == null || randomState == null) return null;
        try {
            NoiseGeneratorSettings settings = generator.generatorSettings().value();
            NoiseRouter router = settings.noiseRouter();
            DensityFunction rawFinal = router.finalDensity();
            if (rawFinal == null) return null;

            PruneState state = new PruneState(!hasCeiling);
            DensityFunction pruned = state.rewrite(rawFinal);
            DensityFunction unwrapped = unwrapSignPreserving(pruned);
            if (!(unwrapped instanceof InterpolatedFunction interp)) {
                return null;
            }
            int cellXz = interp.cellSizeXz();
            int cellY = interp.cellSizeY();
            if (cellXz <= 0 || cellY <= 0 || (16 % cellXz) != 0 || (16 % cellY) != 0) {
                return null;
            }

            DensityFunction coarseDf = unwrapSignPreserving(interp.input());
            DensitySampler coarseSampler = randomState.getSampler(coarseDf);

            DensityFunction surfDf = router.chunkSurfaceLevel();
            DensitySampler surfSampler = (surfDf != null && !(surfDf instanceof ConstantFunction))
                ? randomState.getSampler(surfDf) : null;

            return new HorizonDensity26_3(
                randomState, generator.getBiomeSource(), coarseSampler, surfSampler,
                cellXz, cellY, state.prunedCaves
            );
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    @Override public int cellSizeXz() { return cellSizeXz; }
    @Override public int cellSizeY() { return cellSizeY; }
    @Override public boolean cavesPruned() { return cavesPruned; }

    @Override
    public TileData sampleMacroTile(
        int tileX, int tileZ, int worldMinY, int worldTopY, int seaLevel, boolean allowBandTightening
    ) {
        int baseBlockX = tileX << 6;
        int baseBlockZ = tileZ << 6;
        int cellsXz = 64 / cellSizeXz;
        int chunkCellsXz = 16 / cellSizeXz;
        int sizeX = cellsXz + 1;
        int sizeZ = cellsXz + 1;

        ThreadLocalDensityBufferArena arena = ThreadLocalDensityBufferArena.acquire();
        try {
            SamplerContext ctx = SamplerContext.builder()
                .useBufferArena(arena)
                .enableCaches()
                .build();

            int bandMinY = worldMinY;
            int bandMaxY = worldTopY;
            int[] chunkMinEst = null;
            int[] chunkMaxEst = null;
            int tileMaxEst = seaLevel;

            if (surfaceSampler != null && allowBandTightening) {
                // Use stepBlockY = cellSizeY so 2D SliceFunction$YSampler produces the exact same
                // DensityVolume key as coarseSampler and Climate.Sampler, sharing 100% of 2D caches.
                DensityVolume surfVol = new DensityVolume(
                    sizeX, 1, sizeZ, baseBlockX, 0, baseBlockZ, cellSizeXz, cellSizeY, cellSizeXz
                );
                int tileMinEst = Integer.MAX_VALUE;
                tileMaxEst = Integer.MIN_VALUE;
                chunkMinEst = new int[16];
                chunkMaxEst = new int[16];
                Arrays.fill(chunkMinEst, Integer.MAX_VALUE);
                Arrays.fill(chunkMaxEst, Integer.MIN_VALUE);

                try (ScopedDensityBuffer surfBuf = ctx.acquireBuffer(surfVol)) {
                    surfaceSampler.sampleVolume(ctx, surfBuf, surfVol);
                    float[] sv = surfBuf.values;
                    // Single pass: floor each corner once and update tile + sharing chunk min/max bounds.
                    for (int iz = 0; iz < sizeZ; iz++) {
                        int zRow = iz * sizeX;
                        int cz0 = iz == cellsXz ? 3 : iz / chunkCellsXz;
                        int czPrev = (iz > 0 && iz < cellsXz && (iz % chunkCellsXz) == 0) ? cz0 - 1 : -1;
                        for (int ix = 0; ix < sizeX; ix++) {
                            int est = (int) Math.floor(sv[zRow + ix]);
                            if (est < tileMinEst) tileMinEst = est;
                            if (est > tileMaxEst) tileMaxEst = est;
                            int cx0 = ix == cellsXz ? 3 : ix / chunkCellsXz;
                            int cxPrev = (ix > 0 && ix < cellsXz && (ix % chunkCellsXz) == 0) ? cx0 - 1 : -1;
                            updateChunkEst(chunkMinEst, chunkMaxEst, (cz0 << 2) | cx0, est);
                            if (cxPrev >= 0) updateChunkEst(chunkMinEst, chunkMaxEst, (cz0 << 2) | cxPrev, est);
                            if (czPrev >= 0) {
                                updateChunkEst(chunkMinEst, chunkMaxEst, (czPrev << 2) | cx0, est);
                                if (cxPrev >= 0) updateChunkEst(chunkMinEst, chunkMaxEst, (czPrev << 2) | cxPrev, est);
                            }
                        }
                    }
                }

                bandMinY = Math.max(worldMinY, ((Math.min(tileMinEst, seaLevel) - 16) >> 4) << 4);
                bandMaxY = Math.min(worldTopY, ((Math.max(tileMaxEst, seaLevel) + 32 + 15) >> 4) << 4);
                if (bandMaxY - bandMinY < 32) {
                    bandMaxY = Math.min(worldTopY, bandMinY + 32);
                    bandMinY = Math.max(worldMinY, bandMaxY - 32);
                }
            }

            // Sample primary 3D coarse density volume
            int sizeY = ((bandMaxY - bandMinY) / cellSizeY) + 1;
            DensityVolume vol = new DensityVolume(
                sizeX, sizeY, sizeZ, baseBlockX, bandMinY, baseBlockZ, cellSizeXz, cellSizeY, cellSizeXz
            );
            float[] coarse;
            try (ScopedDensityBuffer buf = ctx.acquireBuffer(vol)) {
                coarseSampler.sampleVolume(ctx, buf, vol);
                coarse = Arrays.copyOf(buf.values, vol.size());
            }

            // Progressive vertical ceiling extension reusing the same hot 2D SamplerContext caches
            boolean topPositive = bandMaxY < worldTopY && anyPositiveOnTopLayer(coarse, sizeX, sizeY, sizeZ);
            for (int ext = 0; ext < MAX_CEILING_EXTENSIONS && topPositive; ext++) {
                int nextMaxY = ext == 0 ? Math.min(worldTopY, bandMaxY + 64) : worldTopY;
                int extraLayers = (nextMaxY - bandMaxY) / cellSizeY;
                if (extraLayers <= 0) break;
                DensityVolume extVol = new DensityVolume(
                    sizeX, extraLayers, sizeZ,
                    baseBlockX, bandMaxY + cellSizeY, baseBlockZ,
                    cellSizeXz, cellSizeY, cellSizeXz
                );
                int newSizeY = sizeY + extraLayers;
                float[] merged = new float[sizeX * newSizeY * sizeZ];
                try (ScopedDensityBuffer extBuf = ctx.acquireBuffer(extVol)) {
                    coarseSampler.sampleVolume(ctx, extBuf, extVol);
                    float[] ev = extBuf.values;
                    for (int iz = 0; iz < sizeZ; iz++) {
                        int zColBase = iz * sizeX;
                        for (int ix = 0; ix < sizeX; ix++) {
                            int col = zColBase + ix;
                            int dstOff = col * newSizeY;
                            System.arraycopy(coarse, col * sizeY, merged, dstOff, sizeY);
                            System.arraycopy(ev, col * extraLayers, merged, dstOff + sizeY, extraLayers);
                        }
                    }
                }
                coarse = merged;
                sizeY = newSizeY;
                bandMaxY = nextMaxY;
                topPositive = bandMaxY < worldTopY && anyPositiveOnTopLayer(coarse, sizeX, sizeY, sizeZ);
            }

            int chunkCeilingMask = 0;
            if (topPositive) {
                int topY = sizeY - 1;
                for (int lcz = 0; lcz < 4; lcz++) {
                    int zStart = lcz * chunkCellsXz;
                    int zEnd = zStart + chunkCellsXz;
                    for (int lcx = 0; lcx < 4; lcx++) {
                        int xStart = lcx * chunkCellsXz;
                        int xEnd = xStart + chunkCellsXz;
                        outer:
                        for (int iz = zStart; iz <= zEnd; iz++) {
                            int zColBase = iz * sizeX;
                            for (int ix = xStart; ix <= xEnd; ix++) {
                                if (coarse[(zColBase + ix) * sizeY + topY] > 0.0F) {
                                    chunkCeilingMask |= 1 << ((lcz << 2) | lcx);
                                    break outer;
                                }
                            }
                        }
                    }
                }
            }

            // Sample 16x16 surface biomes for all 16 chunks in ONE vectorized pass sharing ctx 2D caches
            int sampleBlockY = Math.max(seaLevel, tileMaxEst - 4) & ~3;
            ArrayList<Holder<Biome>> palette = new ArrayList<>(4);
            byte[] biomes16x16 = new byte[256];
            sampleBiomes16x16(ctx, tileX, tileZ, baseBlockX, baseBlockZ, sampleBlockY, palette, biomes16x16);

            @SuppressWarnings("unchecked")
            Holder<Biome>[] paletteArr = palette.toArray(Holder[]::new);
            return new TileData(
                tileX, tileZ, cellSizeXz, cellSizeY, sizeX, sizeY, sizeZ,
                bandMinY, bandMaxY, coarse, chunkCeilingMask, chunkMinEst, chunkMaxEst,
                paletteArr, biomes16x16
            );
        } finally {
            ThreadLocalDensityBufferArena.release(arena);
        }
    }

    private void sampleBiomes16x16(
        SamplerContext ctx, int tileX, int tileZ, int baseBlockX, int baseBlockZ, int sampleBlockY,
        ArrayList<Holder<Biome>> palette, byte[] out16x16
    ) {
        Climate.Sampler climate = randomState.createClimateSampler(ctx);
        if (biomeSource instanceof MultiNoiseBiomeSource mn) {
            // When cellSizeXz == 4, sample on 17x1x17 with stepY = cellSizeY so continents, erosion,
            // ridges, shift_x, shift_z, and offset hit ctx's CacheCells with 100% cache reuse.
            int bSize = (cellSizeXz == 4) ? 17 : 16;
            int stepY = (cellSizeXz == 4) ? cellSizeY : 4;
            DensityVolume bioVol = new DensityVolume(bSize, 1, bSize, baseBlockX, sampleBlockY, baseBlockZ, 4, stepY, 4);
            try (
                ScopedDensityBuffer tBuf = ctx.acquireBuffer(bioVol);
                ScopedDensityBuffer hBuf = ctx.acquireBuffer(bioVol);
                ScopedDensityBuffer cBuf = ctx.acquireBuffer(bioVol);
                ScopedDensityBuffer eBuf = ctx.acquireBuffer(bioVol);
                ScopedDensityBuffer dBuf = ctx.acquireBuffer(bioVol);
                ScopedDensityBuffer wBuf = ctx.acquireBuffer(bioVol)
            ) {
                climate.temperature().sampleVolume(tBuf, bioVol);
                climate.humidity().sampleVolume(hBuf, bioVol);
                climate.continentalness().sampleVolume(cBuf, bioVol);
                climate.erosion().sampleVolume(eBuf, bioVol);
                climate.depth().sampleVolume(dBuf, bioVol);
                climate.weirdness().sampleVolume(wBuf, bioVol);
                float[] tv = tBuf.values, hv = hBuf.values, cv = cBuf.values;
                float[] ev = eBuf.values, dv = dBuf.values, wv = wBuf.values;
                Holder<Biome> lastBiome = null;
                byte lastIdx = 0;
                for (int qz = 0; qz < 16; qz++) {
                    int rowOut = qz << 4;
                    int rowIn = qz * bSize;
                    for (int qx = 0; qx < 16; qx++) {
                        int idx = rowIn + qx;
                        Holder<Biome> biome = mn.getNoiseBiome(
                            Climate.target(tv[idx], hv[idx], cv[idx], ev[idx], dv[idx], wv[idx])
                        );
                        if (biome != lastBiome) {
                            lastBiome = biome;
                            lastIdx = (byte) internBiome(palette, biome);
                        }
                        out16x16[rowOut | qx] = lastIdx;
                    }
                }
            }
            return;
        }
        int baseQx = tileX << 4;
        int baseQz = tileZ << 4;
        int sampleQy = sampleBlockY >> 2;
        BiomeResolver resolver = biomeSource.createResolverForChunk(climate, baseQx, sampleQy, baseQz, 16, 1, 16);
        Holder<Biome> lastBiome = null;
        byte lastIdx = 0;
        for (int qz = 0; qz < 16; qz++) {
            int rowOut = qz << 4;
            for (int qx = 0; qx < 16; qx++) {
                Holder<Biome> biome = resolver.getNoiseBiome(baseQx + qx, sampleQy, baseQz + qz);
                if (biome != lastBiome) {
                    lastBiome = biome;
                    lastIdx = (byte) internBiome(palette, biome);
                }
                out16x16[rowOut | qx] = lastIdx;
            }
        }
    }

    private static void updateChunkEst(int[] minArr, int[] maxArr, int ci, int est) {
        if (est < minArr[ci]) minArr[ci] = est;
        if (est > maxArr[ci]) maxArr[ci] = est;
    }

    private static int internBiome(ArrayList<Holder<Biome>> palette, Holder<Biome> biome) {
        for (int i = 0, n = palette.size(); i < n; i++) {
            if (palette.get(i) == biome) return i;
        }
        int idx = palette.size();
        palette.add(biome);
        return idx;
    }

    private static boolean anyPositiveOnTopLayer(float[] coarse, int sizeX, int sizeY, int sizeZ) {
        int top = sizeY - 1;
        for (int iz = 0; iz < sizeZ; iz++) {
            int zColBase = iz * sizeX;
            for (int ix = 0; ix < sizeX; ix++) {
                if (coarse[(zColBase + ix) * sizeY + top] > 0.0F) return true;
            }
        }
        return false;
    }

    /** Strips strictly sign-preserving outer operations (squeeze, positive mul, zero add, empty blend, cache, holder). */
    private static DensityFunction unwrapSignPreserving(DensityFunction fn) {
        for (int depth = 0; depth < 16; depth++) {
            if (fn instanceof DensityFunctions.HolderHolder hh) {
                fn = hh.function().value();
            } else if (fn instanceof BlendDensityFunction bd) {
                fn = bd.input();
            } else if (fn instanceof CacheFunction cf) {
                fn = cf.input();
            } else if (fn instanceof UnaryFunction uf && uf.type() == UnaryFunction.Type.SQUEEZE) {
                fn = uf.input();
            } else if (fn instanceof BinaryFunction bf) {
                if (bf.type() == BinaryFunction.Type.MUL) {
                    if (bf.right() instanceof ConstantFunction c && c.value() > 0.0F) { fn = bf.left(); continue; }
                    if (bf.left() instanceof ConstantFunction c && c.value() > 0.0F) { fn = bf.right(); continue; }
                } else if (bf.type() == BinaryFunction.Type.ADD) {
                    if (bf.right() instanceof ConstantFunction c && c.value() == 0.0F) { fn = bf.left(); continue; }
                    if (bf.left() instanceof ConstantFunction c && c.value() == 0.0F) { fn = bf.right(); continue; }
                }
                break;
            } else {
                break;
            }
        }
        return fn;
    }

    /**
     * AST pruner: eliminates beardifier, empty blend wrapper, and (when {@code pruneCaves})
     * underground cave branches while leaving shared 2D {@link CacheFunction} holders untouched
     * so {@code DensityFunctionCompiler} deduplicates their {@code CacheId}s with {@code Climate.Sampler}.
     */
    private static final class PruneState implements DfRewriteRule {
        final boolean pruneCaves;
        boolean prunedCaves;
        private final IdentityHashMap<DensityFunction, DensityFunction> memo = new IdentityHashMap<>(64);

        PruneState(boolean pruneCaves) {
            this.pruneCaves = pruneCaves;
        }

        @Override
        public DensityFunction rewrite(DensityFunction fn) {
            DensityFunction cached = memo.get(fn);
            if (cached != null) return cached;
            DensityFunction result = rewriteUncached(fn);
            memo.put(fn, result);
            return result;
        }

        private DensityFunction rewriteUncached(DensityFunction fn) {
            if (fn == SimpleDensityFunction.BEARDIFIER) {
                return DensityFunctions.zero();
            }
            if (fn instanceof BlendDensityFunction bd) {
                return rewrite(bd.input());
            }
            if (fn instanceof DensityFunctions.HolderHolder hh) {
                Optional<ResourceKey<DensityFunction>> keyOpt = hh.function().unwrapKey();
                if (keyOpt.isPresent()) {
                    String path = keyOpt.get().identifier().getPath();
                    if (pruneCaves && isCaveSentinelKey(path)) {
                        prunedCaves = true;
                        return DensityFunctions.constant(CAVE_SENTINEL);
                    }
                    // Preserve shared 2D/3D holders that contain no cave or beardifier nodes
                    // so their CacheFunction identity remains 100% identical to Climate.Sampler.
                    if (isSharedTerrainHolder(path)) {
                        return fn;
                    }
                }
                DensityFunction inner = hh.function().value();
                DensityFunction rewritten = rewrite(inner);
                return rewritten == inner ? fn : rewritten;
            }
            if (pruneCaves && fn instanceof RangeChoiceFunction rc) {
                if (isOverworldCaveBranch(rc)) {
                    prunedCaves = true;
                    return rewrite(rc.input());
                }
            }
            DensityFunction rebuilt = fn.rewriteChildren(this);
            if (rebuilt instanceof BinaryFunction bf) {
                return simplifyBinary(bf);
            }
            return rebuilt;
        }

        private static DensityFunction simplifyBinary(BinaryFunction bf) {
            DensityFunction l = bf.left();
            DensityFunction r = bf.right();
            return switch (bf.type()) {
                case ADD -> {
                    if (r instanceof ConstantFunction c && c.value() == 0.0F) yield l;
                    if (l instanceof ConstantFunction c && c.value() == 0.0F) yield r;
                    if (l instanceof ConstantFunction lc && r instanceof ConstantFunction rc) {
                        yield DensityFunctions.constant(lc.value() + rc.value());
                    }
                    yield bf;
                }
                case SUB -> {
                    if (r instanceof ConstantFunction c && c.value() == 0.0F) yield l;
                    yield bf;
                }
                case MUL -> {
                    if (r instanceof ConstantFunction c) {
                        if (c.value() == 1.0F) yield l;
                        if (c.value() == 0.0F) yield DensityFunctions.zero();
                    }
                    if (l instanceof ConstantFunction c) {
                        if (c.value() == 1.0F) yield r;
                        if (c.value() == 0.0F) yield DensityFunctions.zero();
                    }
                    if (l instanceof ConstantFunction lc && r instanceof ConstantFunction rc) {
                        yield DensityFunctions.constant(lc.value() * rc.value());
                    }
                    yield bf;
                }
                case MIN -> {
                    if (r instanceof ConstantFunction c && (c.value() >= CAVE_SENTINEL || c.value() >= l.range().max())) yield l;
                    if (l instanceof ConstantFunction c && (c.value() >= CAVE_SENTINEL || c.value() >= r.range().max())) yield r;
                    yield bf;
                }
                case MAX -> {
                    if (r instanceof ConstantFunction c && c.value() <= l.range().min()) yield l;
                    if (l instanceof ConstantFunction c && c.value() <= r.range().min()) yield r;
                    yield bf;
                }
                default -> bf;
            };
        }

        private static boolean isCaveSentinelKey(String path) {
            return path.equals("overworld/caves/noodle")
                || path.equals("overworld/caves/entrances");
        }

        private static boolean isSharedTerrainHolder(String path) {
            return path.equals("shift_x") || path.equals("shift_z")
                || path.equals("overworld/ridges") || path.equals("overworld/ridges_folded")
                || path.endsWith("/continents") || path.endsWith("/erosion")
                || path.endsWith("/temperature") || path.endsWith("/vegetation")
                || path.endsWith("/offset") || path.endsWith("/factor")
                || path.endsWith("/jaggedness") || path.endsWith("/depth")
                || path.endsWith("/sloped_cheese") || path.equals("end/sloped_cheese")
                || path.endsWith("/base_3d_noise");
        }

        private static boolean isOverworldCaveBranch(RangeChoiceFunction rc) {
            if (rc.minInclusive() <= -100000.0F && Math.abs(rc.maxExclusive() - 1.5625F) < 1e-4F) {
                return true;
            }
            return referencesCaveNode(rc.whenOutOfRange(), 0);
        }

        private static boolean referencesCaveNode(DensityFunction fn, int depth) {
            if (fn == null || depth > 8) return false;
            if (fn instanceof DensityFunctions.HolderHolder hh) {
                var keyOpt = hh.function().unwrapKey();
                if (keyOpt.isPresent()) {
                    String path = keyOpt.get().identifier().getPath();
                    if (path.contains("caves/") || path.contains("spaghetti") || path.contains("pillars")) {
                        return true;
                    }
                }
                return false;
            }
            if (fn instanceof NoiseFunction nf) {
                var keyOpt = nf.noise().unwrapKey();
                if (keyOpt.isPresent()) {
                    String path = keyOpt.get().identifier().getPath();
                    return path.contains("cave_layer") || path.contains("cave_cheese") || path.contains("spaghetti");
                }
            }
            if (fn instanceof BinaryFunction bf) {
                return referencesCaveNode(bf.left(), depth + 1) || referencesCaveNode(bf.right(), depth + 1);
            }
            if (fn instanceof UnaryFunction uf) {
                return referencesCaveNode(uf.input(), depth + 1);
            }
            if (fn instanceof RangeChoiceFunction rcf) {
                return referencesCaveNode(rcf.whenInRange(), depth + 1) || referencesCaveNode(rcf.whenOutOfRange(), depth + 1);
            }
            return false;
        }
    }
}
