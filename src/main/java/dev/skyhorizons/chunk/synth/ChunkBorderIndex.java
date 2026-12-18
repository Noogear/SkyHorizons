package dev.skyhorizons.chunk.synth;

import dev.skyhorizons.chunk.SkyChunkEncoder;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.ArrayList;
import java.util.List;

/**
 * 16-shard neighbor synergy index enabling cross-chunk lighting continuity, canopy/structure
 * spillover stitching, spatial fast-path coherence (deep ocean / void inheritance), and
 * wavefront underground portal propagation.
 *
 * <p>Reads real loaded neighbors lock-free via Moonrise's {@code moonrise$getFullChunkIfLoaded}
 * and Starlight's {@link SWMRNibbleArray#getVisible(int, int, int)} with zero heap allocations.
 */
final class ChunkBorderIndex {
    static final byte TAG_NORMAL = 0;
    static final byte TAG_VOID = 1;
    static final byte TAG_DEEP_OCEAN = 2;

    // Direction indices: 0=North(-Z), 1=South(+Z), 2=West(-X), 3=East(+X)
    static final int DIR_N = 0, DIR_S = 1, DIR_W = 2, DIR_E = 3;
    private static final int SHARDS = 16;
    private static final int SHARD_MASK = SHARDS - 1;
    private static final int PER_SHARD_SUMMARIES = 256; // 4096 total (~0.5 MB)
    private static final int PER_SHARD_SPILLOVER = 32;  // 512 total target chunks
    private static final int MAX_SPILL_BLOCKS_PER_CHUNK = 192;
    private static final long SPILL_TTL_NS = 30_000_000_000L;

    static final class BorderSummary {
        final byte tag;
        final Holder<Biome> dominantBiome;
        // Packed non-zero boundary block lights (>= 2) per face: (level << 16) | (si << 8) | (ly << 4) | h
        // Null when face has no light emitters (95%+ of Overworld chunks -> zero allocation).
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
                default -> lightE;
            };
        }
    }

    static final class SpilloverEntry {
        final long expiresAtNs;
        final int[] coords; // packed: ((y - minY) << 8) | (z << 4) | x
        final BlockState[] states;
        int count;

        SpilloverEntry(long expiresAtNs) {
            this.expiresAtNs = expiresAtNs;
            this.coords = new int[32];
            this.states = new BlockState[32];
        }
    }

    private static final class Shard {
        final Long2ObjectLinkedOpenHashMap<BorderSummary> summaries = new Long2ObjectLinkedOpenHashMap<>(64);
        final Long2ObjectLinkedOpenHashMap<List<SpillBlock>> spillovers = new Long2ObjectLinkedOpenHashMap<>(16);
        final Long2LongOpenHashMap spillExpiry = new Long2LongOpenHashMap(16);
        volatile int spillCount;
        { spillExpiry.defaultReturnValue(Long.MIN_VALUE); }
    }

    record SpillBlock(int x, int y, int z, BlockState state) {}

    private final Shard[] shards = new Shard[SHARDS];
    private volatile boolean anySyntheticLight;
    private volatile boolean anyVoid;
    private volatile boolean anyDeepOcean;

    ChunkBorderIndex() {
        for (int i = 0; i < SHARDS; i++) {
            shards[i] = new Shard();
        }
    }

    private static long packKey(int cx, int cz) {
        return (cx & 0xFFFFFFFFL) | ((long) cz << 32);
    }

    private Shard shardFor(int cx, int cz) {
        int h = (cx * 31) ^ (cz * 17);
        return shards[h & SHARD_MASK];
    }

    BorderSummary get(int cx, int cz) {
        Shard s = shardFor(cx, cz);
        long key = packKey(cx, cz);
        synchronized (s.summaries) {
            return s.summaries.get(key);
        }
    }

    void put(int cx, int cz, BorderSummary summary) {
        Shard s = shardFor(cx, cz);
        long key = packKey(cx, cz);
        synchronized (s.summaries) {
            if (s.summaries.size() >= PER_SHARD_SUMMARIES) {
                s.summaries.removeFirst();
            }
            s.summaries.putAndMoveToLast(key, summary);
        }
    }

    /**
     * Records a cross-chunk spillover block (e.g. tree canopy or roof eaves) targeting chunk {@code (tx, tz)}.
     */
    void recordSpillover(int tx, int tz, int localX, int worldY, int localZ, BlockState state) {
        if (state.isAir()) return;
        Shard s = shardFor(tx, tz);
        long key = packKey(tx, tz);
        long now = System.nanoTime();
        synchronized (s.spillovers) {
            List<SpillBlock> list = s.spillovers.get(key);
            if (list == null) {
                if (s.spillovers.size() >= PER_SHARD_SPILLOVER) {
                    long oldest = s.spillovers.firstLongKey();
                    s.spillovers.removeFirst();
                    s.spillExpiry.remove(oldest);
                }
                list = new ArrayList<>(16);
                s.spillovers.putAndMoveToLast(key, list);
                s.spillExpiry.put(key, now + SPILL_TTL_NS);
                s.spillCount = s.spillovers.size();
            } else if (list.size() >= MAX_SPILL_BLOCKS_PER_CHUNK) {
                return;
            }
            list.add(new SpillBlock(localX, worldY, localZ, state));
        }
    }

    /**
     * Retrieves and consumes any pending neighbor spillover blocks for chunk {@code (cx, cz)}.
     */
    List<SpillBlock> takeSpillover(int cx, int cz) {
        Shard s = shardFor(cx, cz);
        if (s.spillCount == 0) return null;
        long key = packKey(cx, cz);
        long now = System.nanoTime();
        synchronized (s.spillovers) {
            List<SpillBlock> list = s.spillovers.remove(key);
            if (list == null) return null;
            long exp = s.spillExpiry.remove(key);
            s.spillCount = s.spillovers.size();
            if (exp != Long.MIN_VALUE && now - exp > 0L) return null;
            return list;
        }
    }

    /**
     * Checks if >= 2 cardinal neighbors agree on {@link #TAG_VOID}.
     */
    boolean hasCoherentVoidNeighbors(int cx, int cz) {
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

    /**
     * Returns a coherent deep-ocean biome if >= 2 cardinal neighbors are single-biome deep ocean
     * with the same biome, else {@code null}.
     */
    Holder<Biome> coherentDeepOceanBiome(int cx, int cz) {
        if (!anyDeepOcean) return null;
        Holder<Biome> b0 = null;
        int count = 0;
        for (int d = 0; d < 4; d++) {
            int nx = cx + (d == 2 ? -1 : d == 3 ? 1 : 0);
            int nz = cz + (d == 0 ? -1 : d == 1 ? 1 : 0);
            BorderSummary sum = get(nx, nz);
            if (sum != null && sum.tag == TAG_DEEP_OCEAN && sum.dominantBiome != null) {
                if (b0 == null) {
                    b0 = sum.dominantBiome;
                    count = 1;
                } else if (b0 == sum.dominantBiome) {
                    if (++count >= 2) return b0;
                }
            }
        }
        return null;
    }

    /**
     * Extracts compact non-zero boundary block-light halos from a finished synthetic snapshot
     * and stores the {@link BorderSummary} for neighboring chunks to pull.
     */
    void publishSynthetic(int cx, int cz, SkyChunkEncoder.Snapshot snap, int sectionCount, byte tag, Holder<Biome> dominantBiome) {
        int[] n = null, s = null, w = null, e = null;
        if (snap != null) {
            boolean anyBlockLight = false;
            for (int si = 0; si < sectionCount; si++) {
                if (snap.block[si + 1] != null) {
                    anyBlockLight = true;
                    break;
                }
            }
            if (anyBlockLight) {
                n = extractFaceHalo(snap.block, sectionCount, DIR_N);
                s = extractFaceHalo(snap.block, sectionCount, DIR_S);
                w = extractFaceHalo(snap.block, sectionCount, DIR_W);
                e = extractFaceHalo(snap.block, sectionCount, DIR_E);
            }
        }
        boolean hasHalo = n != null || s != null || w != null || e != null;
        if (tag == TAG_NORMAL && !hasHalo) {
            return; // Zero-allocation fast exit for unlit normal chunks (~95% of Overworld).
        }
        if (hasHalo && !anySyntheticLight) anySyntheticLight = true;
        if (tag == TAG_VOID && !anyVoid) anyVoid = true;
        if (tag == TAG_DEEP_OCEAN && !anyDeepOcean) anyDeepOcean = true;
        put(cx, cz, new BorderSummary(tag, dominantBiome, n, s, w, e));
    }

    private static int[] extractFaceHalo(DataLayer[] blockLayers, int sectionCount, int dir) {
        int[] buf = null;
        int count = 0;
        for (int si = 0; si < sectionCount; si++) {
            DataLayer layer = blockLayers[si + 1];
            if (layer == null) continue;
            for (int ly = 0; ly < 16; ly++) {
                for (int h = 0; h < 16; h++) {
                    int lvl = switch (dir) {
                        case DIR_N -> layer.get(h, ly, 0);
                        case DIR_S -> layer.get(h, ly, 15);
                        case DIR_W -> layer.get(0, ly, h);
                        default -> layer.get(15, ly, h);
                    };
                    if (lvl >= 2) {
                        if (buf == null) buf = new int[32];
                        else if (count == buf.length) {
                            int[] grown = new int[buf.length << 1];
                            System.arraycopy(buf, 0, grown, 0, count);
                            buf = grown;
                        }
                        buf[count++] = (lvl << 16) | (si << 8) | (ly << 4) | h;
                    }
                }
            }
        }
        if (count == 0) return null;
        if (count == buf.length) return buf;
        int[] trimmed = new int[count];
        System.arraycopy(buf, 0, trimmed, 0, count);
        return trimmed;
    }

    /**
     * Pulls cross-chunk block-light seeds from all 4 cardinal neighbors into {@code queue},
     * prioritizing lock-free real loaded chunks via Starlight's {@link SWMRNibbleArray#getVisible}
     * and falling back to synthetic neighbors in {@link ChunkBorderIndex}.
     *
     * @return updated queue tail
     */
    int seedBlockLightFromNeighbors(
        ServerLevel level,
        WorldModel model,
        int cx, int cz,
        SkyChunkEncoder.Snapshot snap,
        LevelChunkSection solidStoneSection,
        int sectionCount,
        int[] queue, int tail, int maxQ
    ) {
        // 0=N(-Z, neighbor z=15 -> our z=0), 1=S(+Z, neighbor z=0 -> our z=15),
        // 2=W(-X, neighbor x=15 -> our x=0), 3=E(+X, neighbor x=0 -> our x=15)
        tail = seedFromNeighborDir(level, model, cx, cz - 1, DIR_S, DIR_N, snap, solidStoneSection, sectionCount, queue, tail, maxQ);
        tail = seedFromNeighborDir(level, model, cx, cz + 1, DIR_N, DIR_S, snap, solidStoneSection, sectionCount, queue, tail, maxQ);
        tail = seedFromNeighborDir(level, model, cx - 1, cz, DIR_E, DIR_W, snap, solidStoneSection, sectionCount, queue, tail, maxQ);
        tail = seedFromNeighborDir(level, model, cx + 1, cz, DIR_W, DIR_E, snap, solidStoneSection, sectionCount, queue, tail, maxQ);
        return tail;
    }

    private int seedFromNeighborDir(
        ServerLevel level, WorldModel model,
        int nx, int nz, int neighborFace, int ourFace,
        SkyChunkEncoder.Snapshot snap, LevelChunkSection solidStoneSection, int sectionCount,
        int[] queue, int tail, int maxQ
    ) {
        if (tail >= maxQ) return tail;
        // Priority 1: Real loaded neighbor chunk via Moonrise lock-free lookup + Starlight SWMRNibbleArray.
        LevelChunk real = level.moonrise$getFullChunkIfLoaded(nx, nz);
        if (real != null) {
            model.observeLoadedChunk(real);
            SWMRNibbleArray[] nibbles = real.starlight$getBlockNibbles();
            if (nibbles == null) return tail;
            int nFixed = (neighborFace == DIR_S || neighborFace == DIR_E) ? 15 : 0;
            int ourFixed = (ourFace == DIR_S || ourFace == DIR_E) ? 15 : 0;
            boolean scanX = (ourFace == DIR_N || ourFace == DIR_S);
            int skipDir = switch (ourFace) {
                case DIR_N -> 3; // DIR_NEG_Z
                case DIR_S -> 4; // DIR_POS_Z
                case DIR_W -> 1; // DIR_NEG_X
                default -> 2;    // DIR_POS_X
            };
            int limit = Math.min(sectionCount, nibbles.length - 1);
            for (int si = 0; si < limit && tail < maxQ; si++) {
                SWMRNibbleArray arr = nibbles[si + 1];
                if (arr == null || !arr.isInitialisedVisible()) continue;
                LevelChunkSection ourSec = snap.sections[si];
                if (ourSec == solidStoneSection) continue;
                for (int ly = 0; ly < 16 && tail < maxQ; ly++) {
                    for (int h = 0; h < 16 && tail < maxQ; h++) {
                        int nLight = scanX ? arr.getVisible(h, ly, nFixed) : arr.getVisible(nFixed, ly, h);
                        if (nLight < 2) continue;
                        int nextLvl = nLight - 1;
                        int ox = scanX ? h : ourFixed;
                        int oz = scanX ? ourFixed : h;
                        tail = injectSeed(snap, ourSec, si, ox, ly, oz, nextLvl, skipDir, queue, tail, maxQ);
                    }
                }
            }
            return tail;
        }

        // Priority 2: Synthetic neighbor summary in ChunkBorderIndex.
        if (!anySyntheticLight) return tail;
        BorderSummary sum = get(nx, nz);
        if (sum == null) return tail;
        int[] halo = sum.lightOnFace(neighborFace);
        if (halo == null) return tail;
        int ourFixed = (ourFace == DIR_S || ourFace == DIR_E) ? 15 : 0;
        boolean scanX = (ourFace == DIR_N || ourFace == DIR_S);
        int skipDir = switch (ourFace) {
            case DIR_N -> 3;
            case DIR_S -> 4;
            case DIR_W -> 1;
            default -> 2;
        };
        for (int i = 0, len = halo.length; i < len && tail < maxQ; i++) {
            int entry = halo[i];
            int nextLvl = ((entry >>> 16) & 15) - 1;
            int si = (entry >>> 8) & 63;
            if (si >= sectionCount) continue;
            LevelChunkSection ourSec = snap.sections[si];
            if (ourSec == solidStoneSection) continue;
            int ly = (entry >>> 4) & 15;
            int h = entry & 15;
            int ox = scanX ? h : ourFixed;
            int oz = scanX ? ourFixed : h;
            tail = injectSeed(snap, ourSec, si, ox, ly, oz, nextLvl, skipDir, queue, tail, maxQ);
        }
        return tail;
    }

    private static int injectSeed(
        SkyChunkEncoder.Snapshot snap, LevelChunkSection ourSec,
        int si, int x, int ly, int z, int nextLvl, int skipDir,
        int[] queue, int tail, int maxQ
    ) {
        if (ourSec != null && !ourSec.hasOnlyAir()) {
            BlockState st = ourSec.getBlockState(x, ly, z);
            if (!st.isAir() && st.canOcclude()) return tail;
        }
        DataLayer layer = snap.block[si + 1];
        if (layer == null) {
            layer = new DataLayer();
            snap.block[si + 1] = layer;
        } else if (layer.get(x, ly, z) >= nextLvl) {
            return tail;
        }
        layer.set(x, ly, z, nextLvl);
        if (nextLvl > 1 && tail < maxQ) {
            queue[tail++] = (skipDir << 22) | (nextLvl << 18) | (si << 12) | (ly << 8) | (z << 4) | x;
        }
        return tail;
    }
}
