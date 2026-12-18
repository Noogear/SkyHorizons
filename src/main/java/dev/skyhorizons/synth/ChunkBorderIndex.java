package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ExpiringLongMap;
import dev.skyhorizons.core.ShardedLongCache;
import dev.skyhorizons.nms.NmsWorldAccess;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Neighbor-aware border summary & spillover index built directly on {@link ShardedLongCache}
 * and {@link ExpiringLongMap}, with Moonrise access delegated to {@link NmsWorldAccess}.
 */
public final class ChunkBorderIndex {
    public static final byte TAG_NORMAL = 0;
    public static final byte TAG_VOID = 1;
    public static final byte TAG_DEEP_OCEAN = 2;

    static final int DIR_N = 0; // z = 0
    static final int DIR_S = 1; // z = 15
    static final int DIR_W = 2; // x = 0
    static final int DIR_E = 3; // x = 15

    private static final int MAX_SUMMARIES = 4096;
    private static final int MAX_SPILLOVER_CHUNKS = 1024;
    private static final int MAX_SPILL_BLOCKS_PER_CHUNK = 96;
    private static final long SPILLOVER_TTL_NS = 120_000_000_000L;

    public record SpillBlock(int x, int y, int z, BlockState state) {}

    static final class BorderSummary {
        final byte tag;
        final Holder<Biome> dominantBiome;
        final int[] lightN, lightS, lightW, lightE;

        BorderSummary(byte tag, Holder<Biome> dominantBiome, int[] lightN, int[] lightS, int[] lightW, int[] lightE) {
            this.tag = tag;
            this.dominantBiome = dominantBiome;
            this.lightN = lightN;
            this.lightS = lightS;
            this.lightW = lightW;
            this.lightE = lightE;
        }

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

    private volatile boolean anyVoid;
    private volatile boolean anyDeepOcean;
    private volatile boolean anySyntheticLight;

    public BorderSummary get(int cx, int cz) {
        return summaries.get(ChunkKeys.pack(cx, cz));
    }

    public void put(int cx, int cz, BorderSummary summary) {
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
        SpilloverEntry entry = spillovers.take(ChunkKeys.pack(cx, cz), System.nanoTime());
        return entry != null && !entry.blocks.isEmpty() ? entry.blocks : null;
    }

    public boolean hasCoherentVoidNeighbors(int cx, int cz) {
        if (!anyVoid) return false;
        int hits = 0;
        BorderSummary n = get(cx, cz - 1); if (n != null && n.tag == TAG_VOID) hits++;
        BorderSummary s = get(cx, cz + 1); if (s != null && s.tag == TAG_VOID) hits++;
        if (hits >= 2) return true;
        BorderSummary w = get(cx - 1, cz); if (w != null && w.tag == TAG_VOID) hits++;
        if (hits >= 2) return true;
        BorderSummary e = get(cx + 1, cz); if (e != null && e.tag == TAG_VOID) hits++;
        return hits >= 2;
    }

    public Holder<Biome> coherentDeepOceanBiome(int cx, int cz) {
        if (!anyDeepOcean) return null;
        BorderSummary n = get(cx, cz - 1);
        BorderSummary s = get(cx, cz + 1);
        BorderSummary w = get(cx - 1, cz);
        BorderSummary e = get(cx + 1, cz);
        Holder<Biome> bn = (n != null && n.tag == TAG_DEEP_OCEAN) ? n.dominantBiome : null;
        Holder<Biome> bs = (s != null && s.tag == TAG_DEEP_OCEAN) ? s.dominantBiome : null;
        Holder<Biome> bw = (w != null && w.tag == TAG_DEEP_OCEAN) ? w.dominantBiome : null;
        Holder<Biome> be = (e != null && e.tag == TAG_DEEP_OCEAN) ? e.dominantBiome : null;
        if (bn != null && (bn == bs || bn == bw || bn == be)) return bn;
        if (bs != null && (bs == bw || bs == be)) return bs;
        if (bw != null && bw == be) return bw;
        return null;
    }

    public void publishSynthetic(int cx, int cz, ChunkFrameEncoder.Snapshot snap, int sectionCount, byte tag, Holder<Biome> dominantBiome) {
        if (snap == null) {
            if (tag == TAG_NORMAL) return;
            if (tag == TAG_VOID && !anyVoid) anyVoid = true;
            else if (tag == TAG_DEEP_OCEAN && !anyDeepOcean) anyDeepOcean = true;
            put(cx, cz, new BorderSummary(tag, dominantBiome, null, null, null, null));
            return;
        }
        int[] lN = null, lS = null, lW = null, lE = null;
        boolean anyBlockLight = false;
        for (int si = 0; si < sectionCount; si++) {
            if (snap.block[si + 1] != null) { anyBlockLight = true; break; }
        }
        if (anyBlockLight) {
            lN = extractFaceHalo(snap.block, sectionCount, true, 0);
            lS = extractFaceHalo(snap.block, sectionCount, true, 15);
            lW = extractFaceHalo(snap.block, sectionCount, false, 0);
            lE = extractFaceHalo(snap.block, sectionCount, false, 15);
        }
        boolean hasHalo = lN != null || lS != null || lW != null || lE != null;
        if (tag == TAG_NORMAL && !hasHalo) return;
        if (hasHalo && !anySyntheticLight) anySyntheticLight = true;
        if (tag == TAG_VOID && !anyVoid) anyVoid = true;
        else if (tag == TAG_DEEP_OCEAN && !anyDeepOcean) anyDeepOcean = true;
        put(cx, cz, new BorderSummary(tag, dominantBiome, lN, lS, lW, lE));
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
        int sectionCount, int[] queue, int tail, int maxQ, SynthScratch pool
    ) {
        tail = seedFromNeighborDir(level, topology, cx, cz - 1, DIR_S, true, 15, 0, SyntheticLighting.DIR_NEG_Z, snap, solidStoneSection, sectionCount, queue, tail, maxQ, pool);
        tail = seedFromNeighborDir(level, topology, cx, cz + 1, DIR_N, true, 0, 15, SyntheticLighting.DIR_POS_Z, snap, solidStoneSection, sectionCount, queue, tail, maxQ, pool);
        tail = seedFromNeighborDir(level, topology, cx - 1, cz, DIR_E, false, 15, 0, SyntheticLighting.DIR_NEG_X, snap, solidStoneSection, sectionCount, queue, tail, maxQ, pool);
        tail = seedFromNeighborDir(level, topology, cx + 1, cz, DIR_W, false, 0, 15, SyntheticLighting.DIR_POS_X, snap, solidStoneSection, sectionCount, queue, tail, maxQ, pool);
        return tail;
    }

    private int seedFromNeighborDir(
        ServerLevel level, WorldTopology topology, int nx, int nz, int neighborFace,
        boolean scanX, int nFixed, int ourFixed, int skipDir,
        ChunkFrameEncoder.Snapshot snap, LevelChunkSection solidStoneSection,
        int sectionCount, int[] queue, int tail, int maxQ, SynthScratch pool
    ) {
        if (tail >= maxQ) return tail;
        LevelChunk realNeighbor = NmsWorldAccess.getFullChunkIfLoaded(level, nx, nz);
        if (realNeighbor != null) {
            if (topology != null) topology.observeLoadedChunk(realNeighbor);
            var blockNibbles = NmsWorldAccess.blockNibbles(realNeighbor);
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
                                tail = injectSeed(snap, ourSec, ourNonAir, si, sectionCount, x, ly, z, nLvl - 1, skipDir, queue, tail, maxQ, pool);
                            }
                        }
                    }
                }
            }
            return tail;
        }
        if (!anySyntheticLight) return tail;
        BorderSummary summary = get(nx, nz);
        if (summary == null) return tail;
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
            tail = injectSeed(snap, ourSec, ourNonAir, si, sectionCount, x, ly, z, nextLvl, skipDir, queue, tail, maxQ, pool);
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
            dl = pool != null ? pool.borrowBlockLayer(si, sectionCount) : new DataLayer();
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
