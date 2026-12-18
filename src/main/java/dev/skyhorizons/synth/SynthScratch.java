package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.NmsWorldGen;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Thread-local zero-allocation scratch buffer pool for the synthesis pipeline,
 * registered in {@link ScratchPool}.
 */
public final class SynthScratch {
    public static final ScratchPool<SynthScratch> POOL = ScratchPool.of(SynthScratch::new);

    public final int[] surface = new int[256];
    public final int[] lightQueue = new int[8192];
    public final boolean[] secHasAir = new boolean[64];
    public final int[] grid5x5 = new int[25];
    public final int[] heights256 = new int[256];
    @SuppressWarnings("unchecked")
    public final Holder<Biome>[] biomes4x4 = new Holder[16];
    @SuppressWarnings("unchecked")
    public final Holder<Biome>[] uniqueBiomes = new Holder[16];

    // Band planning fields populated by Noise3DPipeline / BandPlanner
    public int minEst;
    public int maxEst;
    public boolean hasEstimate;
    public boolean fastVoid;
    public boolean fastDeepOcean;
    public int uniqueBiomeCount;
    public List<StructureStart> affectingStarts;
    public UndergroundWavefront.Hint ugHint;

    private ChunkFrameEncoder.Snapshot pooledSnapshot;
    private DataLayer[] pooledSky;
    private DataLayer[] pooledBlock;
    private long[] pooledHeightmap;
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

    /** Samples the 4x4 biome grid at {@code quartY}, populating {@link #biomes4x4}, {@link #uniqueBiomes}, and {@link #uniqueBiomeCount}. */
    public boolean sampleSurfaceBiomes(NmsWorldGen.QuartBiomeLookup source, int cx, int cz, int quartY, Set<Biome> frozenBiomes) {
        int qxBase = cx << 2, qzBase = cz << 2;
        int uniqueCount = 0;
        boolean hasFrozen = false;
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
                    if (!hasFrozen && frozenBiomes.contains(holder.value())) hasFrozen = true;
                }
            }
        }
        this.uniqueBiomeCount = uniqueCount;
        return hasFrozen;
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
        if (pooledSnapshot == null || pooledSnapshot.sections.length != sectionCount) {
            pooledSnapshot = new ChunkFrameEncoder.Snapshot(sectionCount);
        } else {
            pooledSnapshot.reset();
        }
        return pooledSnapshot;
    }

    /** Zeroes only {@code [0, zeroLimit)} so callers filling {@code [zeroLimit, 2048)} touch each byte once. */
    public DataLayer borrowSkyLayer(int sectionIndex, int sectionCount, int zeroLimit) {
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

    public DataLayer borrowBlockLayer(int sectionIndex, int sectionCount) {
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

    public long[] packHeightmapPooled(int[] surfaceArr, int minY, int maxVal, int heightBits) {
        int valuesPerLong = 64 / heightBits;
        int longsNeeded = (256 + valuesPerLong - 1) / valuesPerLong;
        if (pooledHeightmap == null || pooledHeightmap.length != longsNeeded) {
            pooledHeightmap = new long[longsNeeded];
        } else {
            Arrays.fill(pooledHeightmap, 0L);
        }
        long mask = (1L << heightBits) - 1L;
        for (int i = 0; i < 256; i++) {
            int val = surfaceArr[i] - minY;
            if (val < 0) val = 0;
            else if (val > maxVal) val = maxVal;
            int wordIdx = i / valuesPerLong;
            int bitOff = (i % valuesPerLong) * heightBits;
            pooledHeightmap[wordIdx] |= ((long) val & mask) << bitOff;
        }
        return pooledHeightmap;
    }
}
