package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ExpiringLongMap;
import dev.skyhorizons.core.ShardedLongCache;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Unified neighbor-aware border summary & spillover index built on {@link ShardedLongCache}
 * and {@link ExpiringLongMap}. Exposes height envelopes, uniform biomes, void flags, and block-light
 * halos from both synthetic and loaded real neighbors in a single 4-direction probe per chunk.
 */
public final class ChunkBorderIndex {
    static final int DIR_N = 0; // z = 0  (neighbor at cz - 1, its S face z = 15)
    static final int DIR_S = 1; // z = 15 (neighbor at cz + 1, its N face z = 0)
    static final int DIR_W = 2; // x = 0  (neighbor at cx - 1, its E face x = 15)
    static final int DIR_E = 3; // x = 15 (neighbor at cx + 1, its W face x = 0)

    private static final int MAX_SUMMARIES = 8192;
    private static final int MAX_SPILLOVER_CHUNKS = 1024;
    private static final int MAX_SPILL_BLOCKS_PER_CHUNK = 96;
    private static final long SPILLOVER_TTL_NS = 120_000_000_000L;

    private static final long FLAG_VOID = 1L << 40;
    private static final long FLAG_HAS_HEIGHT = 1L << 41;
    private static final long FLAG_HAS_LIGHT_HALO = 1L << 42;

    public record SpillBlock(int x, int y, int z, BlockState state) {}

    static final class BorderSummary {
        final long packedMeta;
        final Holder<Biome> uniformBiome;
        final int[] lightN, lightS, lightW, lightE;

        BorderSummary(long packedMeta, Holder<Biome> uniformBiome, int[] lightN, int[] lightS, int[] lightW, int[] lightE) {
            this.packedMeta = packedMeta;
            this.uniformBiome = uniformBiome;
            this.lightN = lightN;
            this.lightS = lightS;
            this.lightW = lightW;
            this.lightE = lightE;
        }

        boolean isVoid() { return (packedMeta & FLAG_VOID) != 0; }
        boolean hasHeight() { return (packedMeta & FLAG_HAS_HEIGHT) != 0; }
        boolean hasLightHalo() { return (packedMeta & FLAG_HAS_LIGHT_HALO) != 0; }
        int minSurfaceY() { return (short) packedMeta; }
        int maxSurfaceY() { return (short) (packedMeta >>> 16); }

        int[] lightOnFace(int dir) {
            return switch (dir) {
                case DIR_N -> lightN;
                case DIR_S -> lightS;
                case DIR_W -> lightW;
                case DIR_E -> lightE;
                default -> null;
            };
        }
    }

    private static final BorderSummary VOID_SUMMARY = new BorderSummary(FLAG_VOID, null, null, null, null, null);

    private static final class SpilloverEntry {
        final ArrayList<SpillBlock> blocks = new ArrayList<>(12);
        long expiresAtNs;

        SpilloverEntry(long expiresAtNs) {
            this.expiresAtNs = expiresAtNs;
        }
    }

    private final ShardedLongCache<BorderSummary> summaries = new ShardedLongCache<>(MAX_SUMMARIES);
    private final ExpiringLongMap<SpilloverEntry> spillovers = new ExpiringLongMap<>(
        64, MAX_SPILLOVER_CHUNKS, 10_000_000_000L, e -> e.expiresAtNs);
    private volatile boolean anySynthLightHalo;

    private BorderSummary get(int cx, int cz) {
        return summaries.get(ChunkKeys.pack(cx, cz));
    }

    private void put(int cx, int cz, BorderSummary summary) {
        summaries.put(ChunkKeys.pack(cx, cz), summary);
    }

    public void recordSpillover(int tx, int tz, int localX, int worldY, int localZ, BlockState state) {
        if (state == null || state.isAir()) return;
        long now = System.nanoTime();
        long expiresAt = now + SPILLOVER_TTL_NS;
        long key = ChunkKeys.pack(tx, tz);
        SpillBlock block = new SpillBlock(localX, worldY, localZ, state);
        spillovers.mutateOrPut(key, now, () -> {
            SpilloverEntry created = new SpilloverEntry(expiresAt);
            created.blocks.add(block);
            return created;
        }, existing -> {
            if (existing.blocks.size() < MAX_SPILL_BLOCKS_PER_CHUNK) {
                existing.blocks.add(block);
                existing.expiresAtNs = expiresAt;
            }
        });
    }

    public List<SpillBlock> takeSpillover(int cx, int cz) {
        if (spillovers.isEmpty()) return null;
        SpilloverEntry entry = spillovers.take(ChunkKeys.pack(cx, cz), System.nanoTime());
        return entry != null && !entry.blocks.isEmpty() ? entry.blocks : null;
    }

    /**
     * Lightweight neighbor light-halo check for {@link FlatColumnarCompiler}:
     * performs 4 lock-free {@code getFullChunkIfLoaded} probes and completely skips all 4
     * {@link ShardedLongCache} shard locks whenever no synthetic chunk in this world has emitted block light.
     */
    public boolean probeLightNeighborsFast(ServerLevel level, int cx, int cz, SynthScratch sc) {
        boolean hasLight = false;
        boolean checkSynth = anySynthLightHalo;
        for (int dir = 0; dir < 4; dir++) {
            int nx = dir == DIR_W ? cx - 1 : (dir == DIR_E ? cx + 1 : cx);
            int nz = dir == DIR_N ? cz - 1 : (dir == DIR_S ? cz + 1 : cz);
            LevelChunk real = NmsBridge.INSTANCE.getFullChunkIfLoaded(level, nx, nz);
            sc.realNeighbors[dir] = real;
            if (real != null) {
                sc.synthNeighbors[dir] = null;
                hasLight = true;
            } else if (checkSynth) {
                BorderSummary s = get(nx, nz);
                sc.synthNeighbors[dir] = s;
                if (s != null && s.hasLightHalo()) hasLight = true;
            } else {
                sc.synthNeighbors[dir] = null;
            }
        }
        sc.neighborHasLightHalo = hasLight;
        return hasLight;
    }

    /**
     * Single 4-neighbor probe populating {@link SynthScratch} with real loaded chunks, synthetic summaries,
     * void consensus, height envelope, uniform biome consensus, and block-light presence.
     */
    public void probeNeighbors(ServerLevel level, WorldTopology topology, int cx, int cz, SynthScratch sc) {
        int voidHits = 0;
        int heightHits = 0;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        boolean hasLight = false;

        Holder<Biome> b0 = null, b1 = null, b2 = null;
        Holder<Biome> consensusBiome = null;

        for (int dir = 0; dir < 4; dir++) {
            int nx = dir == DIR_W ? cx - 1 : (dir == DIR_E ? cx + 1 : cx);
            int nz = dir == DIR_N ? cz - 1 : (dir == DIR_S ? cz + 1 : cz);
            LevelChunk real = NmsBridge.INSTANCE.getFullChunkIfLoaded(level, nx, nz);
            if (real != null) {
                sc.realNeighbors[dir] = real;
                sc.synthNeighbors[dir] = null;
                hasLight = true;
                topology.observeLoadedChunk(real);
                Heightmap hm = real.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES);
                if (hm == null) {
                    hm = real.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);
                }
                if (hm != null) {
                    int h0 = hm.getFirstAvailable(0, 0);
                    int h1 = hm.getFirstAvailable(15, 0);
                    int h2 = hm.getFirstAvailable(0, 15);
                    int h3 = hm.getFirstAvailable(15, 15);
                    int h4 = hm.getFirstAvailable(8, 8);
                    int rMin = Math.min(Math.min(Math.min(h0, h1), Math.min(h2, h3)), h4);
                    // Drop the single highest sample so an occasional 1x1 tree trunk hit does not inflate rMax.
                    int max1 = h0, max2 = Integer.MIN_VALUE;
                    if (h1 >= max1) { max2 = max1; max1 = h1; } else if (h1 > max2) { max2 = h1; }
                    if (h2 >= max1) { max2 = max1; max1 = h2; } else if (h2 > max2) { max2 = h2; }
                    if (h3 >= max1) { max2 = max1; max1 = h3; } else if (h3 > max2) { max2 = h3; }
                    if (h4 >= max1) { max2 = max1; max1 = h4; } else if (h4 > max2) { max2 = h4; }
                    int rMax = Math.max(rMin, max2);
                    if (rMin < minY) minY = rMin;
                    if (rMax > maxY) maxY = rMax;
                    heightHits++;
                }
                continue;
            }
            sc.realNeighbors[dir] = null;
            BorderSummary s = get(nx, nz);
            sc.synthNeighbors[dir] = s;
            if (s == null) continue;

            if (s.isVoid()) voidHits++;
            if (s.hasHeight()) {
                int sMin = s.minSurfaceY();
                int sMax = s.maxSurfaceY();
                if (sMin < minY) minY = sMin;
                if (sMax > maxY) maxY = sMax;
                heightHits++;
            }
            if (s.hasLightHalo()) hasLight = true;
            Holder<Biome> ub = s.uniformBiome;
            if (ub != null && consensusBiome == null) {
                if (ub == b0 || ub == b1 || ub == b2) consensusBiome = ub;
                else if (b0 == null) b0 = ub;
                else if (b1 == null) b1 = ub;
                else b2 = ub;
            }
        }

        sc.neighborVoidHits = voidHits;
        sc.neighborHeightHits = heightHits;
        sc.neighborMinSurfaceY = minY;
        sc.neighborMaxSurfaceY = maxY;
        sc.neighborUniformBiome = consensusBiome;
        sc.neighborHasLightHalo = hasLight;
        sc.neighborsProbed = true;
    }

    public void publishVoid(int cx, int cz) {
        put(cx, cz, VOID_SUMMARY);
    }

    public void publishChunk(
        int cx, int cz, ChunkFrameEncoder.Snapshot snap, int sectionCount,
        int minSurfaceY, int maxSurfaceY, int collapseBelowSec, Holder<Biome> uniformBiome
    ) {
        publishChunk(cx, cz, snap.block, sectionCount, minSurfaceY, maxSurfaceY, collapseBelowSec, uniformBiome);
    }

    public void publishChunk(
        int cx, int cz, DataLayer[] blockLayers, int sectionCount,
        int minSurfaceY, int maxSurfaceY, int collapseBelowSec, Holder<Biome> uniformBiome
    ) {
        int[] lN = null, lS = null, lW = null, lE = null;
        boolean anyBlockLight = false;
        if (blockLayers != null) {
            for (int si = 0; si < sectionCount; si++) {
                if (blockLayers[si + 1] != null) { anyBlockLight = true; break; }
            }
        }
        if (anyBlockLight) {
            lN = extractFaceHalo(blockLayers, sectionCount, true, 0);
            lS = extractFaceHalo(blockLayers, sectionCount, true, 15);
            lW = extractFaceHalo(blockLayers, sectionCount, false, 0);
            lE = extractFaceHalo(blockLayers, sectionCount, false, 15);
        }
        boolean hasHalo = lN != null || lS != null || lW != null || lE != null;
        if (hasHalo && !anySynthLightHalo) anySynthLightHalo = true;
        long meta = (minSurfaceY & 0xFFFFL)
            | ((maxSurfaceY & 0xFFFFL) << 16)
            | ((collapseBelowSec & 0xFFL) << 32)
            | FLAG_HAS_HEIGHT
            | (hasHalo ? FLAG_HAS_LIGHT_HALO : 0L);
        put(cx, cz, new BorderSummary(meta, uniformBiome, lN, lS, lW, lE));
    }

    private static int[] extractFaceHalo(DataLayer[] blockLayers, int sectionCount, boolean scanX, int fixedCoord) {
        int[] buf = null;
        int count = 0;
        for (int si = 0; si < sectionCount; si++) {
            DataLayer dl = blockLayers[si + 1];
            if (dl == null) continue;
            for (int ly = 0; ly < 16; ly++) {
                for (int u = 0; u < 16; u++) {
                    int lvl = scanX ? dl.get(u, ly, fixedCoord) : dl.get(fixedCoord, ly, u);
                    if (lvl >= 2) {
                        if (buf == null) buf = new int[32];
                        else if (count == buf.length) buf = Arrays.copyOf(buf, buf.length << 1);
                        buf[count++] = (si << 12) | (ly << 8) | (u << 4) | lvl;
                    }
                }
            }
        }
        if (count == 0) return null;
        return count == buf.length ? buf : Arrays.copyOf(buf, count);
    }

    public int seedBlockLightFromNeighbors(
        ServerLevel level, WorldTopology topology, int cx, int cz,
        ChunkFrameEncoder.Snapshot snap, LevelChunkSection solidStoneSection,
        int sectionCount, int[] queue, int tail, int maxQ, SynthScratch sc
    ) {
        if (!sc.neighborsProbed) {
            probeNeighbors(level, topology, cx, cz, sc);
        }
        if (!sc.neighborHasLightHalo || tail >= maxQ) return tail;
        tail = seedFromCachedDir(sc, DIR_N, DIR_S, true, 15, 0, SyntheticLighting.DIR_NEG_Z, snap, solidStoneSection, sectionCount, queue, tail, maxQ);
        tail = seedFromCachedDir(sc, DIR_S, DIR_N, true, 0, 15, SyntheticLighting.DIR_POS_Z, snap, solidStoneSection, sectionCount, queue, tail, maxQ);
        tail = seedFromCachedDir(sc, DIR_W, DIR_E, false, 15, 0, SyntheticLighting.DIR_NEG_X, snap, solidStoneSection, sectionCount, queue, tail, maxQ);
        tail = seedFromCachedDir(sc, DIR_E, DIR_W, false, 0, 15, SyntheticLighting.DIR_POS_X, snap, solidStoneSection, sectionCount, queue, tail, maxQ);
        return tail;
    }

    private int seedFromCachedDir(
        SynthScratch sc, int dir, int neighborFace,
        boolean scanX, int nFixed, int ourFixed, int skipDir,
        ChunkFrameEncoder.Snapshot snap, LevelChunkSection solidStoneSection,
        int sectionCount, int[] queue, int tail, int maxQ
    ) {
        if (tail >= maxQ) return tail;
        LevelChunk realNeighbor = sc.realNeighbors[dir];
        if (realNeighbor != null) {
            var blockNibbles = NmsBridge.INSTANCE.blockNibbles(realNeighbor);
            if (blockNibbles != null) {
                for (int si = 0; si < sectionCount && tail < maxQ; si++) {
                    LevelChunkSection ourSec = snap.sections[si];
                    if (ourSec == solidStoneSection) continue;
                    int nibbleIdx = si + 1;
                    if (nibbleIdx >= blockNibbles.length) continue;
                    var swmr = blockNibbles[nibbleIdx];
                    if (swmr == null || swmr.isNullNibbleVisible()) continue;
                    boolean ourNonAir = ourSec != null && !ourSec.hasOnlyAir();
                    for (int ly = 0; ly < 16 && tail < maxQ; ly++) {
                        for (int u = 0; u < 16 && tail < maxQ; u++) {
                            int nLvl = scanX ? swmr.getVisible(u, ly, nFixed) : swmr.getVisible(nFixed, ly, u);
                            if (nLvl >= 2) {
                                int x = scanX ? u : ourFixed;
                                int z = scanX ? ourFixed : u;
                                tail = injectSeed(snap, ourSec, ourNonAir, si, sectionCount, x, ly, z, nLvl - 1, skipDir, queue, tail, maxQ, sc);
                            }
                        }
                    }
                }
            }
            return tail;
        }
        BorderSummary summary = sc.synthNeighbors[dir];
        if (summary == null || !summary.hasLightHalo()) return tail;
        int[] halo = summary.lightOnFace(neighborFace);
        if (halo == null) return tail;
        for (int i = 0; i < halo.length && tail < maxQ; i++) {
            int packed = halo[i];
            int si = packed >>> 12;
            if (si < 0 || si >= sectionCount) continue;
            LevelChunkSection ourSec = snap.sections[si];
            if (ourSec == solidStoneSection) continue;
            int ly = (packed >>> 8) & 15;
            int u = (packed >>> 4) & 15;
            int nextLvl = (packed & 15) - 1;
            if (nextLvl <= 0) continue;
            int x = scanX ? u : ourFixed;
            int z = scanX ? ourFixed : u;
            boolean ourNonAir = ourSec != null && !ourSec.hasOnlyAir();
            tail = injectSeed(snap, ourSec, ourNonAir, si, sectionCount, x, ly, z, nextLvl, skipDir, queue, tail, maxQ, sc);
        }
        return tail;
    }

    private static int injectSeed(
        ChunkFrameEncoder.Snapshot snap, LevelChunkSection ourSec, boolean ourNonAir,
        int si, int sectionCount, int x, int ly, int z, int nextLvl, int skipDir,
        int[] queue, int tail, int maxQ, SynthScratch pool
    ) {
        if (ourNonAir && ourSec.getBlockState(x, ly, z).canOcclude()) return tail;
        DataLayer dl = snap.block[si + 1];
        if (dl == null) {
            dl = pool.borrowBlockLayer(si, sectionCount);
            snap.block[si + 1] = dl;
        }
        if (nextLvl > dl.get(x, ly, z)) {
            dl.set(x, ly, z, nextLvl);
            if (nextLvl > 1 && tail < maxQ) {
                queue[tail++] = SyntheticLighting.packBfsEntry(skipDir, nextLvl, si, ly, z, x);
            }
        }
        return tail;
    }
}
