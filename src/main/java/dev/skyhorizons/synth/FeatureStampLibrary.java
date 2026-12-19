package dev.skyhorizons.synth;

import dev.skyhorizons.codec.CanonicalBlockStates;
import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.IsolatedGenWorld;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lazy pre-baked macro feature stamp library for {@link FlatChunkCompiler}.
 *
 * <p>Each baked {@link Stamp} deduplicates its own canonicalized {@link BlockState} palette (typically 2-3 states)
 * and packs {@code (palIdx << 24) | ((dx + 16) << 16) | ((dy + 16) << 8) | (dz + 16)} alongside its XZ bounding box,
 * enabling zero-virtual-dispatch, zero-re-canonicalization, zero-bounds-check interior blitting directly into
 * {@link FlatChunkCompiler}'s flat {@code byte[] mat} grid.</p>
 */
final class FeatureStampLibrary {
    static final int MAX_VARIANTS = 4;
    private static final int MAX_BAKE_ATTEMPTS = 12;
    private static final int ORIGIN_X = 8;
    private static final int ORIGIN_Y = 64;
    private static final int ORIGIN_Z = 8;
    private static final int BAKE_MIN_Y = 48;
    private static final int BAKE_HEIGHT = 64;
    private static final int MAX_SPILL = 4;

    private static final Set<Heightmap.Types> BAKE_HEIGHTMAPS = EnumSet.of(
        Heightmap.Types.WORLD_SURFACE,
        Heightmap.Types.OCEAN_FLOOR,
        Heightmap.Types.MOTION_BLOCKING,
        Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
    );

    enum GroundKind {
        GRASS_OR_DIRT,
        SAND,
        SUGAR_CANE_SAND,
        SNOW_OR_GRASS,
        MUD,
        END_STONE
    }

    /** Immutable pre-canonicalized feature stamp with local palette and XZ bounds for branch-free interior blitting. */
    static final class Stamp {
        final BlockState[] palette;   // <= 128 canonicalized states (typically 2-3: log + leaves)
        final int[] packedBlocks;     // (palIdx << 24) | ((dx + 16) << 16) | ((dy + 16) << 8) | (dz + 16)
        final int minDx, maxDx;
        final int minDz, maxDz;

        Stamp(BlockState[] palette, int[] packedBlocks, int minDx, int maxDx, int minDz, int maxDz) {
            this.palette = palette;
            this.packedBlocks = packedBlocks;
            this.minDx = minDx;
            this.maxDx = maxDx;
            this.minDz = minDz;
            this.maxDz = maxDz;
        }
    }

    static final class BakedFeature {
        final int stepOrdinal;
        final int featureIndex;
        final PlacedFeature placed;
        final Stamp[] variants;
        final int maxWaterDepth;
        final GroundKind groundKind;
        /** Bitmask over {@link FlatSurfacePalette}'s fixed core material IDs (0..15) valid as soil. */
        final int validGroundMask;

        BakedFeature(
            int stepOrdinal, int featureIndex, PlacedFeature placed,
            Stamp[] variants, int maxWaterDepth, GroundKind groundKind, int validGroundMask
        ) {
            this.stepOrdinal = stepOrdinal;
            this.featureIndex = featureIndex;
            this.placed = placed;
            this.variants = variants;
            this.maxWaterDepth = maxWaterDepth;
            this.groundKind = groundKind;
            this.validGroundMask = validGroundMask;
        }
    }

    static final class BiomePlan {
        static final BiomePlan EMPTY_SUPPORTED = new BiomePlan(true, new BakedFeature[0]);
        static final BiomePlan UNSUPPORTED = new BiomePlan(false, new BakedFeature[0]);

        final boolean supported;
        final BakedFeature[] features;

        BiomePlan(boolean supported, BakedFeature[] features) {
            this.supported = supported;
            this.features = features;
        }

        boolean contains(BakedFeature target) {
            for (BakedFeature bf : features) {
                if (bf == target) return true;
            }
            return false;
        }
    }

    private static final class StampScratch {
        final WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(RandomSupport.generateUniqueSeed()));
        final BlockPos.MutableBlockPos origin = new BlockPos.MutableBlockPos();
        final ArrayList<BakedFeature> merged = new ArrayList<>(8);
        final byte[] stampMatIds = new byte[128];
    }

    private static final ScratchPool<StampScratch> SCRATCH = ScratchPool.of(StampScratch::new);

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final MacroFeatureDecorator decorator;
    private final long worldSeed;
    private final PalettedContainerFactory containerFactory;
    private final Holder<Biome> fallbackBiome;
    private static final BakedFeature UNBAKABLE_SENTINEL =
        new BakedFeature(-1, -1, null, new Stamp[0], 0, GroundKind.GRASS_OR_DIRT, 0);

    private final ConcurrentHashMap<PlacedFeature, BakedFeature> featureCache = new ConcurrentHashMap<>(32);
    private final ConcurrentHashMap<PlacedFeature, CompletableFuture<BakedFeature>> bakingInFlight = new ConcurrentHashMap<>(16);
    private final ConcurrentHashMap<Biome, BiomePlan> biomePlanCache = new ConcurrentHashMap<>(32);

    FeatureStampLibrary(ServerLevel level, MacroFeatureDecorator decorator, Holder<Biome> fallbackBiome) {
        this.level = level;
        this.decorator = decorator;
        this.generator = decorator.generator();
        this.worldSeed = decorator.seed();
        this.containerFactory = level.palettedContainerFactory();
        this.fallbackBiome = fallbackBiome;
    }

    BiomePlan planForBiome(Biome biome) {
        return biomePlanCache.computeIfAbsent(biome, this::compileBiomePlan);
    }

    private BiomePlan compileBiomePlan(Biome biome) {
        List<MacroFeatureDecorator.IndexedFeature> list = decorator.featuresForBiome(biome);
        if (list.isEmpty()) return BiomePlan.EMPTY_SUPPORTED;
        ArrayList<BakedFeature> baked = new ArrayList<>(list.size());
        for (int i = 0, n = list.size(); i < n; i++) {
            MacroFeatureDecorator.IndexedFeature f = list.get(i);
            if (NmsBridge.isSnowAndFreezeFeature(f.feature())) continue;
            if (!NmsBridge.isStampBakableFeature(f.feature(), f.path())) return BiomePlan.UNSUPPORTED;
            BakedFeature bf = getOrBakeFeature(f);
            if (bf == UNBAKABLE_SENTINEL) return BiomePlan.UNSUPPORTED;
            if (bf.variants.length > 0) baked.add(bf);
        }
        return baked.isEmpty()
            ? BiomePlan.EMPTY_SUPPORTED
            : new BiomePlan(true, baked.toArray(BakedFeature[]::new));
    }

    /** Single-flight feature baking outside {@code featureCache}'s bucket lock to eliminate cold-start contention. */
    private BakedFeature getOrBakeFeature(MacroFeatureDecorator.IndexedFeature f) {
        PlacedFeature pf = f.feature();
        BakedFeature cached = featureCache.get(pf);
        if (cached != null) return cached;
        CompletableFuture<BakedFeature> created = new CompletableFuture<>();
        CompletableFuture<BakedFeature> existing = bakingInFlight.putIfAbsent(pf, created);
        if (existing != null) return existing.join();
        try {
            BakedFeature raced = featureCache.get(pf);
            if (raced != null) {
                created.complete(raced);
                return raced;
            }
            BakedFeature built = bakeFeature(f);
            BakedFeature result = built != null ? built : UNBAKABLE_SENTINEL;
            featureCache.put(pf, result);
            created.complete(result);
            return result;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            throw t;
        } finally {
            bakingInFlight.remove(pf, created);
        }
    }

    private BakedFeature bakeFeature(MacroFeatureDecorator.IndexedFeature f) {
        GroundKind primary = inferGroundKind(f.path());
        GroundKind[] candidates = primary == GroundKind.GRASS_OR_DIRT
            ? new GroundKind[]{GroundKind.GRASS_OR_DIRT, GroundKind.SNOW_OR_GRASS, GroundKind.SAND, GroundKind.MUD}
            : new GroundKind[]{primary, GroundKind.GRASS_OR_DIRT};

        int maxWater = NmsBridge.INSTANCE.featureMaxWaterDepth(f.feature());
        for (GroundKind kind : candidates) {
            ArrayList<Stamp> variants = new ArrayList<>(MAX_VARIANTS);
            for (int attempt = 0; attempt < MAX_BAKE_ATTEMPTS && variants.size() < MAX_VARIANTS; attempt++) {
                Stamp s = tryBakeOnce(
                    f.feature(), kind,
                    worldSeed ^ (attempt * 0x9E3779B97F4A7C15L) ^ (f.featureIndex() * 0xBF58476D1CE4E5B9L)
                );
                if (s != null) variants.add(s);
            }
            if (!variants.isEmpty()) {
                return new BakedFeature(
                    f.stepOrdinal(), f.featureIndex(), f.feature(),
                    variants.toArray(Stamp[]::new), maxWater, kind, groundMaskFor(kind)
                );
            }
        }
        return null;
    }

    private Stamp tryBakeOnce(PlacedFeature pf, GroundKind kind, long seed) {
        LevelHeightAccessor height = LevelHeightAccessor.create(BAKE_MIN_Y, BAKE_HEIGHT);
        PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(fallbackBiome, containerFactory.biomeStrategy());
        int secCount = height.getSectionsCount();
        LevelChunkSection[] sections = new LevelChunkSection[secCount];
        for (int i = 0; i < secCount; i++) {
            sections[i] = new LevelChunkSection(containerFactory.createForBlockStates(), biomes);
        }
        ProtoChunk proto = new ProtoChunk(
            new ChunkPos(0, 0), UpgradeData.EMPTY, sections,
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            new net.minecraft.world.ticks.ProtoChunkTicks<>(),
            height, containerFactory, null
        );

        BlockState topBlock = switch (kind) {
            case SAND, SUGAR_CANE_SAND -> Blocks.SAND.defaultBlockState();
            case SNOW_OR_GRASS -> Blocks.SNOW_BLOCK.defaultBlockState();
            case MUD -> Blocks.MUD.defaultBlockState();
            case END_STONE -> Blocks.END_STONE.defaultBlockState();
            default -> Blocks.GRASS_BLOCK.defaultBlockState();
        };
        BlockState subBlock = switch (kind) {
            case SAND, SUGAR_CANE_SAND -> Blocks.SANDSTONE.defaultBlockState();
            case MUD -> Blocks.MUD.defaultBlockState();
            case END_STONE -> Blocks.END_STONE.defaultBlockState();
            default -> Blocks.DIRT.defaultBlockState();
        };

        int topSecIdx = (ORIGIN_Y - 1 - BAKE_MIN_Y) >> 4;
        LevelChunkSection padSec = sections[topSecIdx];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                padSec.setBlockState(x, 15, z, topBlock, false);
                padSec.setBlockState(x, 14, z, subBlock, false);
                padSec.setBlockState(x, 13, z, subBlock, false);
                padSec.setBlockState(x, 12, z, subBlock, false);
            }
        }
        if (kind == GroundKind.SUGAR_CANE_SAND) {
            padSec.setBlockState(ORIGIN_X + 1, 15, ORIGIN_Z, Blocks.WATER.defaultBlockState(), false);
        }
        Heightmap.primeHeightmaps(proto, BAKE_HEIGHTMAPS);

        ArrayList<BlockState> palette = new ArrayList<>(4);
        ArrayList<Integer> packed = new ArrayList<>(64);
        int[] bounds = {Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE};

        IsolatedGenWorld.SpilloverSink captureSpill = (tx, tz, lx, wy, lz, st) -> {
            if (st == null || st.isAir() || wy < ORIGIN_Y) return;
            int dx = (tx << 4) + lx - ORIGIN_X;
            int dy = wy - ORIGIN_Y;
            int dz = (tz << 4) + lz - ORIGIN_Z;
            recordStampBlock(palette, packed, bounds, dx, dy, dz, st);
        };

        IsolatedGenWorld world = NmsBridge.INSTANCE.createIsolatedGenWorld(
            level, proto, 0, 0, ORIGIN_Y - 1, Blocks.STONE.defaultBlockState(), captureSpill
        );
        WorldgenRandom rng = new WorldgenRandom(new XoroshiroRandomSource(seed));
        boolean placed;
        try {
            placed = NmsBridge.INSTANCE.placeRawFeature(pf, world, generator, rng, new BlockPos(ORIGIN_X, ORIGIN_Y, ORIGIN_Z));
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
        if (!placed) return null;

        for (int si = 0; si < secCount; si++) {
            LevelChunkSection sec = sections[si];
            if (sec == null || sec.hasOnlyAir()) continue;
            int secBaseY = BAKE_MIN_Y + (si << 4);
            if (secBaseY + 15 < ORIGIN_Y) continue;
            int startLy = Math.max(0, ORIGIN_Y - secBaseY);
            for (int ly = startLy; ly < 16; ly++) {
                int dy = (secBaseY + ly) - ORIGIN_Y;
                if (dy > 239) break;
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState st = sec.getBlockState(x, ly, z);
                        if (!st.isAir()) recordStampBlock(palette, packed, bounds, x - ORIGIN_X, dy, z - ORIGIN_Z, st);
                    }
                }
            }
        }
        LevelChunkSection[] extra = world.extraTopSections();
        int hiExtra = world.highestExtraIndex();
        if (extra != null && hiExtra >= 0) {
            int extraStartY = world.extraTopStartSectionY() << 4;
            for (int ei = 0; ei <= hiExtra; ei++) {
                LevelChunkSection sec = extra[ei];
                if (sec == null || sec.hasOnlyAir()) continue;
                int secBaseY = extraStartY + (ei << 4);
                for (int ly = 0; ly < 16; ly++) {
                    int dy = (secBaseY + ly) - ORIGIN_Y;
                    if (dy < 0 || dy > 239) continue;
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState st = sec.getBlockState(x, ly, z);
                            if (!st.isAir()) recordStampBlock(palette, packed, bounds, x - ORIGIN_X, dy, z - ORIGIN_Z, st);
                        }
                    }
                }
            }
        }

        if (packed.isEmpty()) return null;
        int[] arr = new int[packed.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = packed.get(i);
        return new Stamp(palette.toArray(BlockState[]::new), arr, bounds[0], bounds[1], bounds[2], bounds[3]);
    }

    private static void recordStampBlock(
        ArrayList<BlockState> palette, ArrayList<Integer> packed, int[] bounds,
        int dx, int dy, int dz, BlockState raw
    ) {
        if (dx < -16 || dx > 15 || dy < -16 || dy > 239 || dz < -16 || dz > 15) return;
        BlockState canon = CanonicalBlockStates.canonicalize(raw);
        int palIdx = -1;
        for (int i = 0, n = palette.size(); i < n; i++) {
            if (palette.get(i) == canon) { palIdx = i; break; }
        }
        if (palIdx < 0) {
            if (palette.size() >= 128) return;
            palIdx = palette.size();
            palette.add(canon);
        }
        packed.add((palIdx << 24) | ((dx + 16) << 16) | ((dy + 16) << 8) | (dz + 16));
        if (dx < bounds[0]) bounds[0] = dx;
        if (dx > bounds[1]) bounds[1] = dx;
        if (dz < bounds[2]) bounds[2] = dz;
        if (dz > bounds[3]) bounds[3] = dz;
    }

    /**
     * Branch-minimal direct blitter for uniform-biome chunks (90%+ of chunks):
     * resolves each stamp's 2-3 unique states once and writes directly into raw {@code byte[] mat}.
     */
    int stampUniform(
        int cx, int cz, BiomePlan plan,
        FlatChunkCompiler.Scratch cs, byte[] mat,
        int[] surfaceY, int[] solidTopY, int maxSurfaceY,
        int bandMinY, int bandTopYExclusive, ChunkBorderIndex borderIndex
    ) {
        BakedFeature[] features = plan.features;
        if (features.length == 0) return maxSurfaceY;
        StampScratch sc = SCRATCH.get();
        int baseX = cx << 4, baseZ = cz << 4;
        sc.origin.set(baseX, bandMinY, baseZ);
        long decorationSeed = sc.random.setDecorationSeed(worldSeed, baseX, baseZ);
        boolean[] replaceable = cs.isReplaceable;

        for (int fi = 0; fi < features.length; fi++) {
            BakedFeature bf = features[fi];
            sc.random.setFeatureSeed(decorationSeed, bf.featureIndex, bf.stepOrdinal);
            int attempts = NmsBridge.INSTANCE.evaluateFeatureAttempts(bf.placed, sc.random, sc.origin);
            if (attempts <= 0) continue;
            maxSurfaceY = blitFeatureAttempts(
                cx, cz, bf, attempts, null, sc, cs, mat, replaceable,
                surfaceY, solidTopY, maxSurfaceY, bandMinY, bandTopYExclusive, borderIndex
            );
        }
        return maxSurfaceY;
    }

    /** Direct blitter for multi-biome chunks using pre-resolved {@code colPlans[16]}. */
    int stampMultiBiome(
        int cx, int cz, BiomePlan[] colPlans16, BiomePlan[] uniquePlans, int uniqueCount,
        FlatChunkCompiler.Scratch cs, byte[] mat,
        int[] surfaceY, int[] solidTopY, int maxSurfaceY,
        int bandMinY, int bandTopYExclusive, ChunkBorderIndex borderIndex
    ) {
        StampScratch sc = SCRATCH.get();
        ArrayList<BakedFeature> merged = sc.merged;
        merged.clear();
        for (int i = 0; i < uniqueCount; i++) {
            for (BakedFeature bf : uniquePlans[i].features) {
                if (!merged.contains(bf)) merged.add(bf);
            }
        }
        if (merged.isEmpty()) return maxSurfaceY;
        if (merged.size() > 1) {
            merged.sort((a, b) -> {
                int c = Integer.compare(a.stepOrdinal, b.stepOrdinal);
                return c != 0 ? c : Integer.compare(a.featureIndex, b.featureIndex);
            });
        }

        int baseX = cx << 4, baseZ = cz << 4;
        sc.origin.set(baseX, bandMinY, baseZ);
        long decorationSeed = sc.random.setDecorationSeed(worldSeed, baseX, baseZ);
        boolean[] replaceable = cs.isReplaceable;

        for (int fi = 0, fn = merged.size(); fi < fn; fi++) {
            BakedFeature bf = merged.get(fi);
            sc.random.setFeatureSeed(decorationSeed, bf.featureIndex, bf.stepOrdinal);
            int attempts = NmsBridge.INSTANCE.evaluateFeatureAttempts(bf.placed, sc.random, sc.origin);
            if (attempts <= 0) continue;
            maxSurfaceY = blitFeatureAttempts(
                cx, cz, bf, attempts, colPlans16, sc, cs, mat, replaceable,
                surfaceY, solidTopY, maxSurfaceY, bandMinY, bandTopYExclusive, borderIndex
            );
        }
        return maxSurfaceY;
    }

    private static int blitFeatureAttempts(
        int cx, int cz, BakedFeature bf, int attempts, BiomePlan[] colPlans16,
        StampScratch sc, FlatChunkCompiler.Scratch cs,
        byte[] mat, boolean[] replaceable,
        int[] surfaceY, int[] solidTopY, int maxSurfaceY,
        int bandMinY, int bandTopYExclusive, ChunkBorderIndex borderIndex
    ) {
        Stamp[] variants = bf.variants;
        int variantCount = variants.length;
        int maxWater = bf.maxWaterDepth;
        int groundMask = bf.validGroundMask;
        byte[] stampMatIds = sc.stampMatIds;
        int topLimit = bandTopYExclusive - 2;

        for (int a = 0; a < attempts; a++) {
            int lx = sc.random.nextInt(16);
            int lz = sc.random.nextInt(16);
            if (colPlans16 != null && !colPlans16[((lz >> 2) << 2) | (lx >> 2)].contains(bf)) continue;

            int col = (lz << 4) | lx;
            int solidY = solidTopY[col];
            if (solidY < bandMinY || solidY >= topLimit) continue;
            int sy = surfaceY[col];
            if (sy - (solidY + 1) > maxWater) continue;

            int groundMat = mat[((solidY - bandMinY) << 8) | col] & 0xFF;
            if (groundMat < 16) {
                if ((groundMask & (1 << groundMat)) == 0) continue;
            } else if (!matchesCustomSoil(bf.groundKind, cs.states[groundMat])) {
                continue;
            }

            int placeY = solidY + 1;
            int aboveMat = mat[((placeY - bandMinY) << 8) | col] & 0xFF;
            if (aboveMat != 0 && !replaceable[aboveMat]) continue;

            Stamp stamp = variantCount == 1 ? variants[0] : variants[sc.random.nextInt(variantCount)];
            BlockState[] pal = stamp.palette;
            for (int p = 0, pn = pal.length; p < pn; p++) {
                stampMatIds[p] = (byte) cs.internCanonical(pal[p]);
            }

            int[] packed = stamp.packedBlocks;
            int kn = packed.length;
            if (lx + stamp.minDx >= 0 && lx + stamp.maxDx < 16 && lz + stamp.minDz >= 0 && lz + stamp.maxDz < 16) {
                // Interior fast loop: zero XZ bounds check, zero spillover branch
                for (int k = 0; k < kn; k++) {
                    int entry = packed[k];
                    int ty = placeY + (((entry >>> 8) & 0xFF) - 16);
                    if (ty < bandMinY || ty >= bandTopYExclusive) continue;
                    int tx = lx + (((entry >>> 16) & 0xFF) - 16);
                    int tz = lz + ((entry & 0xFF) - 16);
                    int tcol = (tz << 4) | tx;
                    int idx = ((ty - bandMinY) << 8) | tcol;
                    int existing = mat[idx] & 0xFF;
                    if (existing == 0 || replaceable[existing]) {
                        mat[idx] = stampMatIds[entry >>> 24];
                        int ny = ty + 1;
                        if (ny > surfaceY[tcol]) {
                            surfaceY[tcol] = ny;
                            if (ny > maxSurfaceY) maxSurfaceY = ny;
                        }
                    }
                }
            } else {
                // Border-crossing loop: clips inside [0..15] and records <=4 block canopy spillover
                for (int k = 0; k < kn; k++) {
                    int entry = packed[k];
                    int ty = placeY + (((entry >>> 8) & 0xFF) - 16);
                    if (ty < bandMinY || ty >= bandTopYExclusive) continue;
                    int tx = lx + (((entry >>> 16) & 0xFF) - 16);
                    int tz = lz + ((entry & 0xFF) - 16);
                    if ((tx | tz) >= 0 && tx < 16 && tz < 16) {
                        int tcol = (tz << 4) | tx;
                        int idx = ((ty - bandMinY) << 8) | tcol;
                        int existing = mat[idx] & 0xFF;
                        if (existing == 0 || replaceable[existing]) {
                            mat[idx] = stampMatIds[entry >>> 24];
                            int ny = ty + 1;
                            if (ny > surfaceY[tcol]) {
                                surfaceY[tcol] = ny;
                                if (ny > maxSurfaceY) maxSurfaceY = ny;
                            }
                        }
                    } else if (tx >= -MAX_SPILL && tx < 16 + MAX_SPILL && tz >= -MAX_SPILL && tz < 16 + MAX_SPILL) {
                        borderIndex.recordSpillover(cx + (tx >> 4), cz + (tz >> 4), tx & 15, ty, tz & 15, pal[entry >>> 24]);
                    }
                }
            }
        }
        return maxSurfaceY;
    }

    private static int groundMaskFor(GroundKind kind) {
        return switch (kind) {
            case GRASS_OR_DIRT -> (1 << FlatSurfacePalette.MAT_GRASS)
                | (1 << FlatSurfacePalette.MAT_SNOWY_GRASS)
                | (1 << FlatSurfacePalette.MAT_DIRT)
                | (1 << FlatSurfacePalette.MAT_MYCELIUM)
                | (1 << FlatSurfacePalette.MAT_PODZOL);
            case SAND, SUGAR_CANE_SAND -> (1 << FlatSurfacePalette.MAT_SAND);
            case SNOW_OR_GRASS -> (1 << FlatSurfacePalette.MAT_GRASS)
                | (1 << FlatSurfacePalette.MAT_SNOWY_GRASS)
                | (1 << FlatSurfacePalette.MAT_DIRT)
                | (1 << FlatSurfacePalette.MAT_SNOW)
                | (1 << FlatSurfacePalette.MAT_SNOW_BLOCK);
            case MUD -> (1 << FlatSurfacePalette.MAT_GRASS)
                | (1 << FlatSurfacePalette.MAT_DIRT)
                | (1 << FlatSurfacePalette.MAT_MUD);
            case END_STONE -> (1 << FlatSurfacePalette.MAT_STONE);
        };
    }

    private static boolean matchesCustomSoil(GroundKind kind, BlockState st) {
        if (st == null) return false;
        return switch (kind) {
            case GRASS_OR_DIRT, MUD -> st.is(BlockTags.DIRT);
            case SAND, SUGAR_CANE_SAND -> st.is(BlockTags.SAND);
            case SNOW_OR_GRASS -> st.is(BlockTags.SNOW) || st.is(BlockTags.DIRT);
            case END_STONE -> st.is(Blocks.END_STONE);
        };
    }

    private static GroundKind inferGroundKind(String path) {
        if (path == null) return GroundKind.GRASS_OR_DIRT;
        if (path.contains("sugar_cane")) return GroundKind.SUGAR_CANE_SAND;
        if (path.contains("cactus")) return GroundKind.SAND;
        if (path.contains("ice_spike")) return GroundKind.SNOW_OR_GRASS;
        if (path.contains("mangrove")) return GroundKind.MUD;
        if (path.contains("chorus")) return GroundKind.END_STONE;
        return GroundKind.GRASS_OR_DIRT;
    }
}
