package dev.skyhorizons.chunk.synth;

import dev.skyhorizons.chunk.ChunkFrame;
import dev.skyhorizons.chunk.SkyChunkEncoder;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * Public facade, strategy router, 2.5D fallback, and per-worker scratch pool for off-engine
 * synthetic horizon chunks.
 *
 * <p>Selects the fastest exact strategy for any dimension without environment-name hardcoding
 * ({@link Strategy#VOID}, {@link Strategy#FLAT}, {@link Strategy#NOISE_3D}, or
 * {@link Strategy#COLUMN_2_5D}) and owns the internal subsystem lifecycles.
 */
public final class ChunkSynthesizer {
    public enum Strategy {
        DISABLED,
        VOID,
        NOISE_3D,
        FLAT,
        COLUMN_2_5D
    }

    /** Per-worker reusable scratch workspace avoiding hot-path allocations. */
    static final class Scratch {
        static final ThreadLocal<Scratch> THREAD_LOCAL = ThreadLocal.withInitial(Scratch::new);

        final int[] surface256 = new int[256];
        final int[] lightQueue = new int[8192];
        final boolean[] secHasAir = new boolean[64];
        @SuppressWarnings("unchecked")
        final Holder<Biome>[] biomes4x4 = new Holder[16];
        @SuppressWarnings("unchecked")
        final Holder<Biome>[] uniqueBiomes = new Holder[16];
        final int[] grid5x5 = new int[25];
        final int[] heights256 = new int[256];

        int minEst;
        int maxEst;
        int uniqueCount;
        boolean hasEstimate;
        boolean voidChunk;
        boolean deepOcean;
        List<StructureStart> affectingStarts;
        UndergroundPortalIndex.Hint ugHint;

        private SkyChunkEncoder.Snapshot reusableSnap;
        private DataLayer[] skyLayerPool;
        private DataLayer[] blockLayerPool;
        private SimpleBitStorage heightStorage;
        private int heightStorageBits;
        private int collectedBiomeCount;

        private final Consumer<Holder<Biome>> biomeCollector = h -> {
            int n = collectedBiomeCount;
            if (n >= uniqueBiomes.length) return;
            for (int u = 0; u < n; u++) {
                if (uniqueBiomes[u] == h) return;
            }
            uniqueBiomes[n] = h;
            collectedBiomeCount = n + 1;
        };

        int collectUniqueBiomes(LevelChunkSection[] sections) {
            collectedBiomeCount = 0;
            for (int si = 0; si < sections.length && collectedBiomeCount < uniqueBiomes.length; si++) {
                sections[si].getBiomes().getAll(biomeCollector);
            }
            return collectedBiomeCount;
        }

        SkyChunkEncoder.Snapshot borrowSnapshot(int sectionCount) {
            if (reusableSnap == null || reusableSnap.sections.length != sectionCount) {
                reusableSnap = new SkyChunkEncoder.Snapshot(sectionCount);
            } else {
                reusableSnap.reset();
            }
            return reusableSnap;
        }

        /** Zeroes only {@code [0, zeroLimit)} so callers filling {@code [zeroLimit, 2048)} touch each byte once. */
        DataLayer borrowSkyLayer(int sectionIndex, int sectionCount, int zeroLimit) {
            if (skyLayerPool == null || skyLayerPool.length < sectionCount) {
                skyLayerPool = new DataLayer[sectionCount];
            }
            DataLayer layer = skyLayerPool[sectionIndex];
            if (layer == null) {
                layer = new DataLayer();
                skyLayerPool[sectionIndex] = layer;
            } else if (zeroLimit > 0) {
                Arrays.fill(layer.getData(), 0, zeroLimit, (byte) 0);
            }
            return layer;
        }

        DataLayer borrowBlockLayer(int sectionIndex, int sectionCount) {
            if (blockLayerPool == null || blockLayerPool.length < sectionCount) {
                blockLayerPool = new DataLayer[sectionCount];
            }
            DataLayer layer = blockLayerPool[sectionIndex];
            if (layer == null) {
                layer = new DataLayer();
                blockLayerPool[sectionIndex] = layer;
            } else {
                Arrays.fill(layer.getData(), (byte) 0);
            }
            return layer;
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

    private final ServerLevel level;
    private final SkyChunkEncoder encoder;
    private final Strategy strategy;
    private final WorldModel model;
    private final UndergroundPortalIndex undergroundPortals;
    private final LongConsumer onUndergroundUpgrade;
    private final SynthTemplates templates;
    private final SyntheticLighting lighting;
    private final Noise3DSynthesizer noise3D;

    // 2.5D fallback fields (populated only when strategy == COLUMN_2_5D).
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final SynthNmsAdapter.QuartBiomeLookup noiseBiomeSource;
    private final PalettedContainerFactory containerFactory;
    private final int minY;
    private final int maxY;
    private final int minSectionY;
    private final int sectionCount;
    private final int seaLevel;
    private final int heightBits;

    public ChunkSynthesizer(
        ServerLevel level,
        SkyChunkEncoder encoder,
        boolean enabled,
        boolean structuresEnabled,
        boolean treesEnabled,
        LongConsumer onUndergroundUpgrade
    ) {
        this.level = level;
        this.encoder = encoder;
        this.onUndergroundUpgrade = onUndergroundUpgrade;
        this.containerFactory = level.palettedContainerFactory();
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();

        if (!enabled) {
            this.strategy = Strategy.DISABLED;
            this.model = null;
            this.undergroundPortals = null;
            this.templates = null;
            this.lighting = null;
            this.noise3D = null;
            this.generator = null;
            this.randomState = null;
            this.noiseBiomeSource = null;
            this.minY = level.getMinY();
            this.maxY = minY + level.getHeight() - 1;
            this.seaLevel = 63;
            this.heightBits = Mth.ceillog2(level.getHeight() + 1);
            return;
        }

        var chunkSource = level.getChunkSource();
        ChunkGenerator unwrapped = SynthNmsAdapter.unwrapGenerator(chunkSource.getGenerator());
        RandomState rs = chunkSource.randomState();
        this.generator = unwrapped;
        this.randomState = rs;
        this.model = WorldModel.introspect(level, unwrapped, rs);
        this.minY = model.minY();
        this.maxY = minY + model.worldHeight() - 1;
        this.seaLevel = model.seaLevel();
        this.heightBits = Mth.ceillog2(model.worldHeight() + 1);

        this.undergroundPortals = new UndergroundPortalIndex();
        ChunkBorderIndex borderIndex = new ChunkBorderIndex();

        LevelChunkSection solidStoneSection = new LevelChunkSection(
            new PalettedContainer<>(model.defaultBlock(), containerFactory.blockStatesStrategy()),
            new PalettedContainer<>(model.fallbackBiome(), containerFactory.biomeStrategy())
        );
        solidStoneSection.recalcBlockCounts();
        byte[] solidStoneBytes = encoder.preEncodeSection(solidStoneSection);

        this.lighting = new SyntheticLighting(
            level, model, borderIndex, solidStoneSection, minY, minSectionY, sectionCount
        );
        this.templates = new SynthTemplates(level, encoder, model, solidStoneSection, solidStoneBytes, lighting);

        Climate.Sampler climateSampler = SynthNmsAdapter.resolveSampler(rs);
        this.noiseBiomeSource = SynthNmsAdapter.resolveNoiseBiomeSource(unwrapped.getBiomeSource(), rs, climateSampler);

        if (unwrapped instanceof NoiseBasedChunkGenerator nbcg && SynthNmsAdapter.HAS_NOISE_3D) {
            Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
            StructureIndex structures = structuresEnabled
                ? new StructureIndex(level, unwrapped, rs, climateSampler, model.hasCeiling())
                : null;
            SurfaceFeatureDecorator decorator = treesEnabled
                ? new SurfaceFeatureDecorator(level, unwrapped)
                : null;
            this.noise3D = new Noise3DSynthesizer(
                level, encoder, nbcg, rs, biomeRegistry, noiseBiomeSource,
                model, templates, lighting, borderIndex, undergroundPortals,
                (structures != null && structures.isUsable()) ? structures : null,
                (decorator != null && decorator.isUsable()) ? decorator : null,
                onUndergroundUpgrade
            );
            this.strategy = Strategy.NOISE_3D;
        } else if (unwrapped instanceof FlatLevelSource flat) {
            this.noise3D = null;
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
            } else {
                templates.bakeFlatTemplate(flat, layers, topNonAir, lighting);
                this.strategy = Strategy.FLAT;
            }
        } else {
            this.noise3D = null;
            this.strategy = looksLikeVoidGenerator(unwrapped, rs) ? Strategy.VOID : Strategy.COLUMN_2_5D;
        }
    }

    public Strategy strategy() {
        return strategy;
    }

    public boolean isActive() {
        return strategy != Strategy.DISABLED && strategy != Strategy.VOID;
    }

    public WorldModel worldModel() {
        return model;
    }

    public ChunkFrame synthesize(int cx, int cz) {
        return switch (strategy) {
            case DISABLED, VOID -> encoder.empty;
            case NOISE_3D -> noise3D.synthesize(cx, cz);
            case FLAT -> templates.instantiateFlat(cx, cz);
            case COLUMN_2_5D -> synthesizeColumn25D(cx, cz);
        };
    }

    public void scanUndergroundAroundPlayer(int bx, int by, int bz, int vanillaRadius, int horizonRadius) {
        if (undergroundPortals == null || !isActive()) return;
        undergroundPortals.scanAroundPlayer(
            level, model.supportsUndergroundHints(), bx, by, bz, vanillaRadius, horizonRadius, onUndergroundUpgrade
        );
    }

    private ChunkFrame synthesizeColumn25D(int cx, int cz) {
        if (noiseBiomeSource == null) return encoder.empty;
        Scratch sc = Scratch.THREAD_LOCAL.get();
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
        PalettedContainer<Holder<Biome>> sharedBiomes = templates.buildProjectedBiomeContainer(biomes4x4);

        int firstActiveSec = Math.max(0, (Math.max(minY, minTerrainY - 2) >> 4) - minSectionY);
        int lastActiveSec = Math.min(sectionCount - 1, (Math.max(maxSurfaceY - 1, minY) >> 4) - minSectionY);
        SkyChunkEncoder.Snapshot snap = sc.borrowSnapshot(sectionCount);
        snap.fastSection = templates.solidStoneSection;
        snap.fastSectionBytes = templates.solidStoneBytes;
        for (int i = 0; i < firstActiveSec; i++) {
            snap.sections[i] = templates.solidStoneSection;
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

        snap.heights.put(Heightmap.Types.WORLD_SURFACE, sc.packHeightmapPooled(surface, minY, level.getHeight(), heightBits));
        if (model.hasSky()) {
            lighting.fillSkyLight(snap, surface, minSurfaceY, maxSurfaceY, snap.sections, sc);
        }
        return encoder.packSynthetic(cx, cz, snap);
    }

    private boolean looksLikeVoidGenerator(ChunkGenerator gen, RandomState rs) {
        try {
            if (gen.getBaseHeight(0, 0, Heightmap.Types.WORLD_SURFACE_WG, level, rs) > minY) return false;
            if (gen.getBaseHeight(64, 64, Heightmap.Types.WORLD_SURFACE_WG, level, rs) > minY) return false;
            if (gen.getBaseHeight(-64, 64, Heightmap.Types.WORLD_SURFACE_WG, level, rs) > minY) return false;
            if (gen.getBaseHeight(64, -64, Heightmap.Types.WORLD_SURFACE_WG, level, rs) > minY) return false;
            return true;
        } catch (RuntimeException | LinkageError ignored) {
            return true;
        }
    }
}
