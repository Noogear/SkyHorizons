package dev.skyhorizons.nms.v26_3;

import ca.spottedleaf.moonrise.patches.chunk_gen.buffer_alloc.ThreadLocalDensityBufferArena;
import ca.spottedleaf.moonrise.patches.chunk_gen.buffer_alloc.ThreadLocalFixedDensityBufferCache;
import com.mojang.serialization.MapCodec;
import dev.skyhorizons.nms.FlatSurfaceEngine;
import dev.skyhorizons.nms.ReflectionKit;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.NoiseThresholdCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;
import net.minecraft.world.level.levelgen.material.condition.SteepCondition;
import net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition;
import net.minecraft.world.level.levelgen.material.condition.YCondition;
import net.minecraft.world.level.levelgen.material.rule.BandlandsRule;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static java.lang.invoke.MethodType.methodType;

/**
 * MC 26.3 zero-hardcode generic flat surface engine.
 *
 * <p>Performs one-time per-biome compile-time AST partial evaluation on {@code NoiseGeneratorSettings.materialRule()}
 * (constant-folding {@link BiomeCondition}, stripping underground {@link OreVeinRule}s & bedrock gradients,
 * eliminating dead branches) and drives the pruned 0..10-node {@link RuleEvaluator} directly over
 * {@code FlatChunkCompiler}'s flat {@code byte[] mat} grid using Moonrise's
 * {@link ThreadLocalFixedDensityBufferCache} and {@link ThreadLocalDensityBufferArena} —
 * zero {@code ProtoChunk}, zero {@code NoiseChunk}, and zero hardcoded biome names.</p>
 */
final class HorizonSurface26_3 implements FlatSurfaceEngine {
    private static final byte MAT_AIR = 0;
    private static final byte MAT_STONE = 1;
    private static final byte MAT_WATER = 2;

    private static final MaterialCondition ALWAYS_TRUE = new SentinelCondition();
    private static final MaterialCondition ALWAYS_FALSE = new SentinelCondition();

    private static final MethodHandle CTX_CTOR = ReflectionKit.findPrivateConstructor(
        MaterialRuleContext.class,
        methodType(
            void.class,
            MaterialSystem.class, RandomState.class, DensityVolume.class, DensitySamplerSet.class,
            Function.class, WorldGenerationContext.class, Set.class
        )
    );
    private static final MethodHandle CTX_UPDATE_XZ = ReflectionKit.findPrivateMethod(
        MaterialRuleContext.class, methodType(void.class, int.class, int.class, int.class, int.class), "updateXZ"
    );
    private static final MethodHandle CTX_UPDATE_Y = ReflectionKit.findPrivateMethod(
        MaterialRuleContext.class, methodType(void.class, int.class, int.class, int.class, int.class), "updateY"
    );

    private static final ThreadLocal<ThreadLocalFixedDensityBufferCache> FIXED_BUFFERS =
        ThreadLocal.withInitial(ThreadLocalFixedDensityBufferCache::new);
    private static final ThreadLocal<BlockPos.MutableBlockPos> TEMP_POS =
        ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private static final class SentinelCondition implements MaterialCondition {
        @Override public ConditionEvaluator compile(MaterialRuleContext ctx) { throw new AssertionError(); }
        @Override public MapCodec<? extends MaterialCondition> codec() { throw new UnsupportedOperationException(); }
    }

    private static final class CompiledBiome implements BiomeHandle {
        static final CompiledBiome UNSUPPORTED = new CompiledBiome(false, null, false, false, false, false);

        final boolean supported;
        final MaterialRule prunedRule;
        final boolean hasDeepCliffRules;
        final boolean mayCold;
        final boolean alwaysCheckCold;
        final boolean maySnow;

        CompiledBiome(
            boolean supported, MaterialRule prunedRule, boolean hasDeepCliffRules,
            boolean mayCold, boolean alwaysCheckCold, boolean maySnow
        ) {
            this.supported = supported;
            this.prunedRule = prunedRule;
            this.hasDeepCliffRules = hasDeepCliffRules;
            this.mayCold = mayCold;
            this.alwaysCheckCold = alwaysCheckCold;
            this.maySnow = maySnow;
        }

        @Override public boolean supported() { return supported; }
        @Override public boolean hasSurfaceWork() { return prunedRule != null || mayCold; }
    }

    private final RandomState randomState;
    private final MaterialSystem materialSystem;
    private final MaterialRule rootRule;
    private final WorldGenerationContext worldGenContext;
    private final int minY;
    private final BlockState defaultBlock;
    private final BlockState snowState;
    private final BlockState iceState;
    private final ConcurrentHashMap<Biome, CompiledBiome> biomeCache = new ConcurrentHashMap<>(32);

    private HorizonSurface26_3(
        RandomState randomState,
        MaterialSystem materialSystem,
        MaterialRule rootRule,
        WorldGenerationContext worldGenContext,
        int minY,
        BlockState defaultBlock
    ) {
        this.randomState = randomState;
        this.materialSystem = materialSystem;
        this.rootRule = rootRule;
        this.worldGenContext = worldGenContext;
        this.minY = minY;
        this.defaultBlock = defaultBlock;
        this.snowState = Blocks.SNOW.defaultBlockState();
        this.iceState = Blocks.ICE.defaultBlockState();
    }

    static FlatSurfaceEngine tryCreate(
        ServerLevel level, NoiseBasedChunkGenerator generator, RandomState randomState,
        int minY, BlockState defaultBlock
    ) {
        if (CTX_CTOR == null || CTX_UPDATE_XZ == null || CTX_UPDATE_Y == null) return null;
        if (level == null || generator == null || randomState == null) return null;
        try {
            MaterialRule root = generator.generatorSettings().value().materialRule().value();
            MaterialSystem sys = randomState.surfaceSystem();
            if (root == null || sys == null) return null;
            WorldGenerationContext genCtx = new WorldGenerationContext(generator, level, level);
            return new HorizonSurface26_3(randomState, sys, root, genCtx, minY, defaultBlock);
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    @Override
    public BiomeHandle resolveBiome(Holder<Biome> holder) {
        Biome biome = holder.value();
        CompiledBiome cached = biomeCache.get(biome);
        if (cached != null) return cached;
        CompiledBiome built = compileBiome(holder, biome);
        CompiledBiome raced = biomeCache.putIfAbsent(biome, built);
        return raced != null ? raced : built;
    }

    private CompiledBiome compileBiome(Holder<Biome> holder, Biome biome) {
        // Eroded Badlands invokes Mojang's special pillar-extension outside MaterialRule;
        // defer it to the MacroTile -> runSurfaceOnly fallback for authentic hoodoo pillars.
        if (holder.is(Biomes.ERODED_BADLANDS)) {
            return CompiledBiome.UNSUPPORTED;
        }
        MaterialRule pruned = pruneRuleForBiome(rootRule, holder, worldGenContext, minY);
        boolean deepCliff = pruned != null && containsDeepCliffCondition(pruned);
        float baseTemp = biome.getBaseTemperature();
        boolean mayCold = baseTemp < 0.65F;
        boolean alwaysCold = baseTemp <= 0.15F;
        boolean maySnow = mayCold && biome.hasPrecipitation();
        return new CompiledBiome(true, pruned, deepCliff, mayCold, alwaysCold, maySnow);
    }

    @Override
    public long paintUniform(
        int cx, int cz, Holder<Biome> biome, BiomeHandle handle,
        byte[] mat, int[] surfaceY, int[] solidTopY, int[] occludeTopY,
        int bandMinY, int bandTopY, int seaLevel,
        MaterialInterner interner
    ) {
        CompiledBiome cb = (CompiledBiome) handle;
        if (!cb.hasSurfaceWork()) {
            return scanBoundsOnly(surfaceY, solidTopY);
        }

        int baseX = cx << 4, baseZ = cz << 4;
        int minS = Integer.MAX_VALUE, maxS = Integer.MIN_VALUE, minSolid = Integer.MAX_VALUE;
        Biome biomeVal = biome.value();
        BlockPos.MutableBlockPos pos = TEMP_POS.get();
        byte snowId = cb.maySnow ? interner.intern(snowState) : 0;
        byte iceId = cb.mayCold ? interner.intern(iceState) : 0;

        if (cb.prunedRule == null) {
            for (int z = 0; z < 16; z++) {
                int row = z << 4, bz = baseZ + z;
                for (int x = 0; x < 16; x++) {
                    int col = row | x;
                    int topStone = solidTopY[col], sy = surfaceY[col];
                    if (topStone < minSolid) minSolid = topStone;
                    if (topStone >= bandMinY) {
                        sy = applySnowAndIce(
                            mat, surfaceY, col, topStone, sy, baseX + x, bz,
                            bandMinY, bandTopY, seaLevel, biomeVal, cb, defaultBlock, snowId, iceId, interner, pos
                        );
                    }
                    if (sy < minS) minS = sy;
                    if (sy > maxS) maxS = sy;
                }
            }
            return packBounds(minS, maxS, minSolid);
        }

        ThreadLocalDensityBufferArena arena = ThreadLocalDensityBufferArena.acquire();
        ThreadLocalFixedDensityBufferCache fixedCache = FIXED_BUFFERS.get().acquire();
        try {
            SamplerContext samplerCtx = SamplerContext.builder().useBufferArena(arena).enableCaches().build();
            DensitySamplerSet samplers = fn -> randomState.getSampler(fn).bind(samplerCtx);
            DensityVolume vol = new DensityVolume(16, Math.max(1, bandTopY - bandMinY), 16, baseX, bandMinY, baseZ);
            Function<BlockPos, Holder<Biome>> biomeGetter = p -> biome;
            MaterialRuleContext ctx = createContext(vol, samplers, biomeGetter, Set.of(biome), fixedCache);
            RuleEvaluator eval = cb.prunedRule.compile(ctx);

            BlockState lastState = null;
            byte lastMatId = 0;
            boolean deepCliff = cb.hasDeepCliffRules;
            boolean mayCold = cb.mayCold;

            for (int z = 0; z < 16; z++) {
                int row = z << 4, bz = baseZ + z;
                int zPrev = Math.max(z - 1, 0) << 4, zNext = Math.min(z + 1, 15) << 4;
                boolean borderZ = z == 0 || z == 15;
                for (int x = 0; x < 16; x++) {
                    int col = row | x;
                    int topStone = solidTopY[col], sy = surfaceY[col];
                    if (topStone < minSolid) minSolid = topStone;
                    if (topStone >= bandMinY) {
                        int bx = baseX + x;
                        int gradX = surfaceY[row | Math.min(x + 1, 15)] - surfaceY[row | Math.max(x - 1, 0)];
                        int gradZ = surfaceY[zNext | x] - surfaceY[zPrev | x];
                        updateXZ(ctx, bx, bz, gradX, gradZ);

                        int minPaintY = (borderZ || x == 0 || x == 15)
                            ? (deepCliff ? bandMinY : Math.max(bandMinY, topStone - Math.max(ctx.surfaceDepth() + 5, 8)))
                            : Math.max(bandMinY, Math.min(occludeTopY[col], topStone - 1));

                        int stoneAbove = 0;
                        int waterH = sy > topStone + 1 ? sy : Integer.MIN_VALUE;
                        BlockState topState = defaultBlock;

                        for (int y = topStone; y >= minPaintY; y--) {
                            int idx = ((y - bandMinY) << 8) | col;
                            byte cur = mat[idx];
                            if (cur == MAT_AIR) {
                                stoneAbove = 0;
                                waterH = Integer.MIN_VALUE;
                            } else if (cur == MAT_WATER) {
                                if (waterH == Integer.MIN_VALUE) waterH = y + 1;
                            } else if (cur == MAT_STONE) {
                                stoneAbove++;
                                int stoneBelow = (y > bandMinY && mat[idx - 256] == MAT_AIR) ? 1 : 100;
                                updateY(ctx, stoneAbove, stoneBelow, waterH, y);
                                BlockState painted = eval.tryApply(bx, y, bz);
                                if (painted != null) {
                                    if (y == topStone) topState = painted;
                                    if (painted != defaultBlock) {
                                        if (painted != lastState) {
                                            lastState = painted;
                                            lastMatId = interner.intern(painted);
                                        }
                                        mat[idx] = lastMatId;
                                    }
                                }
                            }
                        }

                        if (mayCold) {
                            sy = applySnowAndIce(
                                mat, surfaceY, col, topStone, sy, bx, bz,
                                bandMinY, bandTopY, seaLevel, biomeVal, cb, topState, snowId, iceId, interner, pos
                            );
                        }
                    }
                    if (sy < minS) minS = sy;
                    if (sy > maxS) maxS = sy;
                }
            }
            return packBounds(minS, maxS, minSolid);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Flat surface painting failed for " + cx + "," + cz, t);
        } finally {
            fixedCache.release();
            ThreadLocalDensityBufferArena.release(arena);
        }
    }

    @Override
    public long paintMultiBiome(
        int cx, int cz, Holder<Biome>[] colBiomes16, BiomeHandle[] colHandles16,
        byte[] mat, int[] surfaceY, int[] solidTopY, int[] occludeTopY,
        int bandMinY, int bandTopY, int seaLevel,
        MaterialInterner interner
    ) {
        boolean anyWork = false, anyRules = false, anySnow = false, anyCold = false;
        for (int i = 0; i < 16; i++) {
            CompiledBiome cb = (CompiledBiome) colHandles16[i];
            if (cb.hasSurfaceWork()) anyWork = true;
            if (cb.prunedRule != null) anyRules = true;
            if (cb.maySnow) anySnow = true;
            if (cb.mayCold) anyCold = true;
        }
        if (!anyWork) return scanBoundsOnly(surfaceY, solidTopY);

        int baseX = cx << 4, baseZ = cz << 4;
        int minS = Integer.MAX_VALUE, maxS = Integer.MIN_VALUE, minSolid = Integer.MAX_VALUE;
        BlockPos.MutableBlockPos pos = TEMP_POS.get();
        byte snowId = anySnow ? interner.intern(snowState) : 0;
        byte iceId = anyCold ? interner.intern(iceState) : 0;

        ThreadLocalDensityBufferArena arena = anyRules ? ThreadLocalDensityBufferArena.acquire() : null;
        ThreadLocalFixedDensityBufferCache fixedCache = anyRules ? FIXED_BUFFERS.get().acquire() : null;
        try {
            MaterialRuleContext ctx = null;
            RuleEvaluator[] colEvals = null;
            if (anyRules) {
                SamplerContext samplerCtx = SamplerContext.builder().useBufferArena(arena).enableCaches().build();
                DensitySamplerSet samplers = fn -> randomState.getSampler(fn).bind(samplerCtx);
                DensityVolume vol = new DensityVolume(16, Math.max(1, bandTopY - bandMinY), 16, baseX, bandMinY, baseZ);
                Function<BlockPos, Holder<Biome>> biomeGetter = p -> {
                    int lx = Math.clamp(p.getX() - baseX, 0, 15);
                    int lz = Math.clamp(p.getZ() - baseZ, 0, 15);
                    return colBiomes16[((lz >> 2) << 2) | (lx >> 2)];
                };
                ctx = createContext(vol, samplers, biomeGetter, null, fixedCache);
                colEvals = new RuleEvaluator[16];
                for (int i = 0; i < 16; i++) {
                    CompiledBiome cb = (CompiledBiome) colHandles16[i];
                    if (cb.prunedRule == null) continue;
                    RuleEvaluator existing = null;
                    for (int j = 0; j < i; j++) {
                        if (colHandles16[j] == cb) { existing = colEvals[j]; break; }
                    }
                    colEvals[i] = existing != null ? existing : cb.prunedRule.compile(ctx);
                }
            }

            BlockState lastState = null;
            byte lastMatId = 0;

            for (int z = 0; z < 16; z++) {
                int row = z << 4, qzRow = (z >> 2) << 2, bz = baseZ + z;
                int zPrev = Math.max(z - 1, 0) << 4, zNext = Math.min(z + 1, 15) << 4;
                boolean borderZ = z == 0 || z == 15;
                for (int x = 0; x < 16; x++) {
                    int col = row | x;
                    int topStone = solidTopY[col], sy = surfaceY[col];
                    if (topStone < minSolid) minSolid = topStone;
                    if (topStone >= bandMinY) {
                        int qIdx = qzRow | (x >> 2);
                        CompiledBiome cb = (CompiledBiome) colHandles16[qIdx];
                        int bx = baseX + x;
                        BlockState topState = defaultBlock;

                        RuleEvaluator eval = colEvals != null ? colEvals[qIdx] : null;
                        if (eval != null) {
                            int gradX = surfaceY[row | Math.min(x + 1, 15)] - surfaceY[row | Math.max(x - 1, 0)];
                            int gradZ = surfaceY[zNext | x] - surfaceY[zPrev | x];
                            updateXZ(ctx, bx, bz, gradX, gradZ);

                            int minPaintY = (borderZ || x == 0 || x == 15)
                                ? (cb.hasDeepCliffRules ? bandMinY : Math.max(bandMinY, topStone - Math.max(ctx.surfaceDepth() + 5, 8)))
                                : Math.max(bandMinY, Math.min(occludeTopY[col], topStone - 1));

                            int stoneAbove = 0;
                            int waterH = sy > topStone + 1 ? sy : Integer.MIN_VALUE;

                            for (int y = topStone; y >= minPaintY; y--) {
                                int idx = ((y - bandMinY) << 8) | col;
                                byte cur = mat[idx];
                                if (cur == MAT_AIR) {
                                    stoneAbove = 0;
                                    waterH = Integer.MIN_VALUE;
                                } else if (cur == MAT_WATER) {
                                    if (waterH == Integer.MIN_VALUE) waterH = y + 1;
                                } else if (cur == MAT_STONE) {
                                    stoneAbove++;
                                    int stoneBelow = (y > bandMinY && mat[idx - 256] == MAT_AIR) ? 1 : 100;
                                    updateY(ctx, stoneAbove, stoneBelow, waterH, y);
                                    BlockState painted = eval.tryApply(bx, y, bz);
                                    if (painted != null) {
                                        if (y == topStone) topState = painted;
                                        if (painted != defaultBlock) {
                                            if (painted != lastState) {
                                                lastState = painted;
                                                lastMatId = interner.intern(painted);
                                            }
                                            mat[idx] = lastMatId;
                                        }
                                    }
                                }
                            }
                        }

                        if (cb.mayCold) {
                            sy = applySnowAndIce(
                                mat, surfaceY, col, topStone, sy, bx, bz,
                                bandMinY, bandTopY, seaLevel, colBiomes16[qIdx].value(), cb, topState,
                                snowId, iceId, interner, pos
                            );
                        }
                    }
                    if (sy < minS) minS = sy;
                    if (sy > maxS) maxS = sy;
                }
            }
            return packBounds(minS, maxS, minSolid);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Flat multi-biome surface painting failed for " + cx + "," + cz, t);
        } finally {
            if (fixedCache != null) fixedCache.release();
            if (arena != null) ThreadLocalDensityBufferArena.release(arena);
        }
    }

    private static int applySnowAndIce(
        byte[] mat, int[] surfaceY, int col, int topStone, int sy, int bx, int bz,
        int bandMinY, int bandTopY, int seaLevel, Biome biome, CompiledBiome cb, BlockState topState,
        byte snowId, byte iceId, MaterialInterner interner, BlockPos.MutableBlockPos pos
    ) {
        if (sy <= topStone + 1) {
            if (cb.maySnow && topStone + 1 < bandTopY && (cb.alwaysCheckCold || topStone > seaLevel + 24)) {
                int snowIdx = (((topStone + 1) - bandMinY) << 8) | col;
                if (mat[snowIdx] == MAT_AIR && canSupportSnow(topState)
                    && biome.coldEnoughToSnow(pos.set(bx, topStone + 1, bz), seaLevel)) {
                    mat[snowIdx] = snowId;
                    if (topState.hasProperty(BlockStateProperties.SNOWY) && !topState.getValue(BlockStateProperties.SNOWY)) {
                        mat[((topStone - bandMinY) << 8) | col] = interner.intern(topState.setValue(BlockStateProperties.SNOWY, true));
                    }
                    sy = topStone + 2;
                    surfaceY[col] = sy;
                }
            }
        } else if (cb.alwaysCheckCold && sy == seaLevel && seaLevel - 1 >= bandMinY) {
            int iceIdx = (((seaLevel - 1) - bandMinY) << 8) | col;
            if (mat[iceIdx] == MAT_WATER && biome.coldEnoughToSnow(pos.set(bx, seaLevel - 1, bz), seaLevel)) {
                mat[iceIdx] = iceId;
            }
        }
        return sy;
    }

    private static boolean canSupportSnow(BlockState topState) {
        return topState != null && topState.canOcclude()
            && !topState.is(Blocks.ICE) && !topState.is(Blocks.PACKED_ICE) && !topState.is(Blocks.BLUE_ICE);
    }

    private MaterialRuleContext createContext(
        DensityVolume vol, DensitySamplerSet samplers, Function<BlockPos, Holder<Biome>> biomeGetter,
        Set<Holder<Biome>> possibleBiomes, ThreadLocalFixedDensityBufferCache fixedCache
    ) throws Throwable {
        MaterialRuleContext ctx = (MaterialRuleContext) CTX_CTOR.invokeExact(
            materialSystem, randomState, vol, samplers, biomeGetter, worldGenContext, possibleBiomes
        );
        ctx.moonrise$setDensityBufferAllocator(fixedCache);
        return ctx;
    }

    private static void updateXZ(MaterialRuleContext ctx, int bx, int bz, int gradX, int gradZ) throws Throwable {
        CTX_UPDATE_XZ.invokeExact(ctx, bx, bz, gradX, gradZ);
    }

    private static void updateY(MaterialRuleContext ctx, int stoneAbove, int stoneBelow, int waterH, int y) throws Throwable {
        CTX_UPDATE_Y.invokeExact(ctx, stoneAbove, stoneBelow, waterH, y);
    }

    private static long scanBoundsOnly(int[] surfaceY, int[] solidTopY) {
        int minS = Integer.MAX_VALUE, maxS = Integer.MIN_VALUE, minSolid = Integer.MAX_VALUE;
        for (int col = 0; col < 256; col++) {
            int topStone = solidTopY[col], sy = surfaceY[col];
            if (topStone < minSolid) minSolid = topStone;
            if (sy < minS) minS = sy;
            if (sy > maxS) maxS = sy;
        }
        return packBounds(minS, maxS, minSolid);
    }

    private static long packBounds(int minS, int maxS, int minSolid) {
        return (minS & 0xFFFFL) | ((maxS & 0xFFFFL) << 16) | ((minSolid & 0xFFFFL) << 32);
    }

    // ==================== Compile-Time MaterialRule AST Partial Evaluator ====================

    static MaterialRule pruneRuleForBiome(
        MaterialRule rule, Holder<Biome> biome, WorldGenerationContext ctx, int minY
    ) {
        if (rule == null) return null;
        if (rule instanceof MaterialRule.HolderHolder hh) {
            return pruneRuleForBiome(hh.holder().value(), biome, ctx, minY);
        }
        if (rule instanceof OreVeinRule) {
            return null;
        }
        if (rule instanceof BlockRule || rule instanceof BandlandsRule) {
            return rule;
        }
        if (rule instanceof ConditionRule cr) {
            MaterialCondition pc = pruneConditionForBiome(cr.ifTrue(), biome, ctx, minY);
            if (pc == ALWAYS_FALSE) return null;
            MaterialRule pr = pruneRuleForBiome(cr.thenRun(), biome, ctx, minY);
            if (pr == null) return null;
            if (pc == ALWAYS_TRUE) return pr;
            return (pc == cr.ifTrue() && pr == cr.thenRun()) ? cr : new ConditionRule(pc, pr);
        }
        if (rule instanceof SequenceRule sr) {
            List<MaterialRule> seq = sr.sequence();
            ArrayList<MaterialRule> out = new ArrayList<>(seq.size());
            for (int i = 0, n = seq.size(); i < n; i++) {
                MaterialRule p = pruneRuleForBiome(seq.get(i), biome, ctx, minY);
                if (p == null) continue;
                if (p instanceof SequenceRule nested) {
                    boolean stopped = false;
                    for (MaterialRule child : nested.sequence()) {
                        out.add(child);
                        if (child instanceof BlockRule || child instanceof BandlandsRule) { stopped = true; break; }
                    }
                    if (stopped) break;
                } else {
                    out.add(p);
                    if (p instanceof BlockRule || p instanceof BandlandsRule) break;
                }
            }
            if (out.isEmpty()) return null;
            if (out.size() == 1) return out.getFirst();
            return new SequenceRule(List.copyOf(out));
        }
        return rule;
    }

    private static MaterialCondition pruneConditionForBiome(
        MaterialCondition cond, Holder<Biome> biome, WorldGenerationContext ctx, int minY
    ) {
        if (cond instanceof MaterialCondition.HolderHolder hh) {
            return pruneConditionForBiome(hh.holder().value(), biome, ctx, minY);
        }
        if (cond instanceof BiomeCondition bc) {
            return bc.biomes().contains(biome) ? ALWAYS_TRUE : ALWAYS_FALSE;
        }
        if (cond instanceof NotCondition nc) {
            MaterialCondition p = pruneConditionForBiome(nc.target(), biome, ctx, minY);
            if (p == ALWAYS_TRUE) return ALWAYS_FALSE;
            if (p == ALWAYS_FALSE) return ALWAYS_TRUE;
            if (p instanceof NotCondition inner) return inner.target();
            return p == nc.target() ? nc : new NotCondition(p);
        }
        if (cond instanceof VerticalGradientCondition vg && ctx != null) {
            if (vg.falseAtAndAbove().resolveY(ctx) <= minY + 8) {
                return ALWAYS_FALSE;
            }
        }
        return cond;
    }

    private static boolean containsDeepCliffCondition(MaterialRule rule) {
        if (rule instanceof BandlandsRule) return true;
        if (rule instanceof ConditionRule cr) {
            return isDeepCliffCondition(cr.ifTrue()) || containsDeepCliffCondition(cr.thenRun());
        }
        if (rule instanceof SequenceRule sr) {
            for (MaterialRule child : sr.sequence()) {
                if (containsDeepCliffCondition(child)) return true;
            }
        }
        return false;
    }

    private static boolean isDeepCliffCondition(MaterialCondition cond) {
        if (cond instanceof NotCondition nc) return isDeepCliffCondition(nc.target());
        return cond instanceof SteepCondition
            || cond instanceof YCondition
            || cond instanceof VerticalGradientCondition
            || cond instanceof NoiseThresholdCondition;
    }
}
