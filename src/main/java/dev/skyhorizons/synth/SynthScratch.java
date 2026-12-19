package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.IsolatedGenWorld;
import dev.skyhorizons.nms.MacroDensitySampler;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Thread-local zero-allocation scratch buffer pool for the synthesis pipeline,
 * registered in {@link ScratchPool}.
 */
public final class SynthScratch {
    public static final ScratchPool<SynthScratch> POOL = ScratchPool.of(SynthScratch::new);

    /**
     * Transferable buffer bundle owning a {@link ChunkFrameEncoder.Snapshot}, pooled light layers,
     * heightmap long array, and buried-occlusion thresholds so stage 1 (Synth) can hand off to
     * stage 2 (Encode) without ThreadLocal aliasing or steady-state GC allocation.
     */
    static final class SnapshotBuffers {
        ChunkFrameEncoder.Snapshot snap;
        private DataLayer[] pooledSky;
        private DataLayer[] pooledBlock;
        private long[] pooledHeightmap;
        final int[] occludeTopY = new int[256];
        int maxOccludeY = Integer.MIN_VALUE;
        boolean allowOcclude;
        BlockState filler;

        ChunkFrameEncoder.Snapshot borrowSnapshot(int sectionCount) {
            if (snap == null || snap.sections.length != sectionCount) {
                snap = new ChunkFrameEncoder.Snapshot(sectionCount);
            } else {
                snap.reset();
            }
            return snap;
        }

        DataLayer borrowSkyLayer(int sectionIndex, int sectionCount, int zeroLimit) {
            if (pooledSky == null) {
                pooledSky = new DataLayer[sectionCount];
            } else if (pooledSky.length < sectionCount) {
                pooledSky = Arrays.copyOf(pooledSky, sectionCount);
            }
            DataLayer layer = pooledSky[sectionIndex];
            if (layer == null) {
                layer = new DataLayer();
                pooledSky[sectionIndex] = layer;
            } else if (zeroLimit > 0) {
                Arrays.fill(layer.getData(), 0, Math.min(2048, zeroLimit), (byte) 0);
            }
            return layer;
        }

        DataLayer borrowBlockLayer(int sectionIndex, int sectionCount) {
            if (pooledBlock == null) {
                pooledBlock = new DataLayer[sectionCount];
            } else if (pooledBlock.length < sectionCount) {
                pooledBlock = Arrays.copyOf(pooledBlock, sectionCount);
            }
            DataLayer layer = pooledBlock[sectionIndex];
            if (layer == null) {
                layer = new DataLayer();
                pooledBlock[sectionIndex] = layer;
            } else {
                Arrays.fill(layer.getData(), (byte) 0);
            }
            return layer;
        }

        long[] packHeightmapPooled(int[] surfaceArr, int minY, int maxVal, int heightBits) {
            int valuesPerLong = 64 / heightBits;
            int longsNeeded = (256 + valuesPerLong - 1) / valuesPerLong;
            long[] out = pooledHeightmap;
            if (out == null || out.length != longsNeeded) {
                out = pooledHeightmap = new long[longsNeeded];
            }
            long mask = (1L << heightBits) - 1L;
            int idx = 0;
            for (int w = 0; w < longsNeeded; w++) {
                long word = 0L;
                int end = Math.min(256, idx + valuesPerLong);
                for (int bitOff = 0; idx < end; idx++, bitOff += heightBits) {
                    int val = surfaceArr[idx] - minY;
                    if (val < 0) val = 0;
                    else if (val > maxVal) val = maxVal;
                    word |= ((long) val & mask) << bitOff;
                }
                out[w] = word;
            }
            return out;
        }

        void reset() {
            if (snap != null) snap.reset();
            allowOcclude = false;
            maxOccludeY = Integer.MIN_VALUE;
            filler = null;
        }
    }

    public final int[] surface = new int[256];
    public final int[] lightQueue = new int[8192];
    public final boolean[] secHasAir = new boolean[64];
    public final int[] grid5x5 = new int[25];
    public final int[] heights256 = new int[256];
    @SuppressWarnings("unchecked")
    public final Holder<Biome>[] biomes4x4 = new Holder[16];
    @SuppressWarnings("unchecked")
    public final Holder<Biome>[] uniqueBiomes = new Holder[16];

    // Unified 4-neighbor probe results (0=N, 1=S, 2=W, 3=E), cleared in finally after each chunk
    public final LevelChunk[] realNeighbors = new LevelChunk[4];
    public final ChunkBorderIndex.BorderSummary[] synthNeighbors = new ChunkBorderIndex.BorderSummary[4];
    public boolean neighborsProbed;
    public int neighborVoidHits;
    public int neighborHeightHits;
    public int neighborMinSurfaceY;
    public int neighborMaxSurfaceY;
    public Holder<Biome> neighborUniformBiome;
    public boolean neighborHasLightHalo;

    // Pre-decoration (bare terrain) surface bounds captured before MacroFeatureDecorator places trees
    public int terrainMinSurfaceY;
    public int terrainMaxSurfaceY;
    public boolean hasTerrainSurfaceBounds;

    // Band planning fields populated by Noise3DPipeline / BandPlanner
    public int minEst;
    public int maxEst;
    public boolean hasEstimate;
    public boolean fastVoid;
    public int uniqueBiomeCount;
    public List<StructureStart> affectingStarts;
    public UndergroundWavefront.Hint ugHint;
    public MacroDensitySampler.TileData macroTile;

    private final SnapshotBuffers defaultBuffers = new SnapshotBuffers();
    private SnapshotBuffers activeBuffers = defaultBuffers;
    private final IsolatedGenWorld pooledGenWorld = NmsBridge.INSTANCE.createIsolatedGenWorld();
    private int collectedBiomeCount;

    private final Consumer<Holder<Biome>> biomeCollector = h -> {
        int n = collectedBiomeCount;
        if (n >= uniqueBiomes.length) return;
        for (int i = 0; i < n; i++) {
            if (uniqueBiomes[i] == h) return;
        }
        uniqueBiomes[n] = h;
        collectedBiomeCount = n + 1;
    };

    void attachBuffers(SnapshotBuffers bufs) {
        this.activeBuffers = bufs != null ? bufs : defaultBuffers;
    }

    void detachBuffers() {
        this.activeBuffers = defaultBuffers;
    }

    SnapshotBuffers activeBuffers() {
        return activeBuffers;
    }

    IsolatedGenWorld borrowGenWorld(
        ServerLevel level, ProtoChunk proto, int cx, int cz, int seaLevel,
        BlockState belowBandFiller, IsolatedGenWorld.SpilloverSink spilloverSink
    ) {
        pooledGenWorld.bind(level, proto, cx, cz, seaLevel, belowBandFiller, spilloverSink);
        return pooledGenWorld;
    }

    void unbindGenWorld() {
        pooledGenWorld.unbind();
    }

    /** Releases strong references to neighbors so thread-local scratch never pins unloaded chunks. */
    public void clearNeighbors() {
        neighborsProbed = false;
        neighborUniformBiome = null;
        hasTerrainSurfaceBounds = false;
        macroTile = null;
        pooledGenWorld.unbind();
        for (int i = 0; i < 4; i++) {
            realNeighbors[i] = null;
            synthNeighbors[i] = null;
        }
    }

    /**
     * Samples the 4x4 biome grid at {@code quartY}, populating {@link #biomes4x4}, {@link #uniqueBiomes},
     * and {@link #uniqueBiomeCount}. When {@code expectedUniform} is non-null (from neighbor consensus),
     * verifies the 4 corners + center first (5 lookups); if all match, skips the remaining 11 lookups.
     */
    public void sampleSurfaceBiomes(
        NmsBridge.QuartBiomeLookup source, int cx, int cz, int quartY, Holder<Biome> expectedUniform
    ) {
        int qxBase = cx << 2, qzBase = cz << 2;
        if (expectedUniform != null) {
            Holder<Biome> b00 = source.getNoiseBiome(qxBase, quartY, qzBase);
            if (b00 == expectedUniform) {
                Holder<Biome> b30 = source.getNoiseBiome(qxBase + 3, quartY, qzBase);
                if (b30 == expectedUniform) {
                    Holder<Biome> b03 = source.getNoiseBiome(qxBase, quartY, qzBase + 3);
                    if (b03 == expectedUniform) {
                        Holder<Biome> b33 = source.getNoiseBiome(qxBase + 3, quartY, qzBase + 3);
                        if (b33 == expectedUniform) {
                            Holder<Biome> b22 = source.getNoiseBiome(qxBase + 2, quartY, qzBase + 2);
                            if (b22 == expectedUniform) {
                                uniqueBiomes[0] = expectedUniform;
                                uniqueBiomeCount = 1;
                                return;
                            }
                        }
                    }
                }
            }
        }

        int uniqueCount = 0;
        for (int qz = 0; qz < 4; qz++) {
            int row = qz << 2;
            for (int qx = 0; qx < 4; qx++) {
                Holder<Biome> holder = source.getNoiseBiome(qxBase + qx, quartY, qzBase + qz);
                biomes4x4[row | qx] = holder;
                boolean seen = false;
                for (int u = 0; u < uniqueCount; u++) {
                    if (uniqueBiomes[u] == holder) { seen = true; break; }
                }
                if (!seen) {
                    uniqueBiomes[uniqueCount++] = holder;
                }
            }
        }
        this.uniqueBiomeCount = uniqueCount;
    }

    public int collectUniqueBiomes(LevelChunkSection[] sections) {
        collectedBiomeCount = 0;
        for (int si = 0; si < sections.length && collectedBiomeCount < uniqueBiomes.length; si++) {
            LevelChunkSection sec = sections[si];
            if (sec != null) {
                sec.getBiomes().getAll(biomeCollector);
            }
        }
        return collectedBiomeCount;
    }

    public ChunkFrameEncoder.Snapshot borrowSnapshot(int sectionCount) {
        return activeBuffers.borrowSnapshot(sectionCount);
    }

    /** Zeroes only {@code [0, zeroLimit)} so callers filling {@code [zeroLimit, 2048)} touch each byte once. */
    public DataLayer borrowSkyLayer(int sectionIndex, int sectionCount, int zeroLimit) {
        return activeBuffers.borrowSkyLayer(sectionIndex, sectionCount, zeroLimit);
    }

    public DataLayer borrowBlockLayer(int sectionIndex, int sectionCount) {
        return activeBuffers.borrowBlockLayer(sectionIndex, sectionCount);
    }

    public long[] packHeightmapPooled(int[] surfaceArr, int minY, int maxVal, int heightBits) {
        return activeBuffers.packHeightmapPooled(surfaceArr, minY, maxVal, heightBits);
    }
}
