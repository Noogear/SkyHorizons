package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrameEncoder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.Arrays;
import java.util.function.Predicate;

/**
 * Fast synthetic sky-light and block-light synthesizer with direct nibble-array writes,
 * pooled {@link DataLayer}s, full-emitter shortcuts, and zero-lookup neighbor halo seeding.
 */
final class SyntheticLighting {
    private static final DataLayer FULL_SKY_LIGHT = createFullSkyLayer();
    private static final DataLayer EMPTY_DARK_LIGHT = new DataLayer();
    private static final Predicate<BlockState> LIGHT_EMITTER = s -> s.getLightEmission() > 0;
    private static final Predicate<BlockState> NON_FULL_LIGHT = s -> s.getLightEmission() < 15;
    private static final Predicate<BlockState> IS_WATER = s -> s.getBlock() == Blocks.WATER;
    private static final Predicate<BlockState> NOT_WATER = s -> s.getBlock() != Blocks.WATER;

    static final int DIR_NONE = 0, DIR_NEG_X = 1, DIR_POS_X = 2, DIR_NEG_Z = 3, DIR_POS_Z = 4, DIR_NEG_Y = 5, DIR_POS_Y = 6;

    /** Single source of truth for block-light BFS queue entry bit-packing (shared with {@link ChunkBorderIndex}). */
    static int packBfsEntry(int skipDir, int level, int si, int ly, int z, int x) {
        return (skipDir << 22) | (level << 18) | (si << 12) | (ly << 8) | (z << 4) | x;
    }

    private final ServerLevel level;
    private final WorldTopology topology;
    private final ChunkBorderIndex borderIndex;
    private final LevelChunkSection solidStoneSection;
    private final int minY, minSectionY, sectionCount;

    SyntheticLighting(ServerLevel level, WorldTopology topology, ChunkBorderIndex borderIndex,
                      LevelChunkSection solidStoneSection, int minY, int minSectionY, int sectionCount) {
        this.level = level;
        this.topology = topology;
        this.borderIndex = borderIndex;
        this.solidStoneSection = solidStoneSection;
        this.minY = minY;
        this.minSectionY = minSectionY;
        this.sectionCount = sectionCount;
    }

    void fillSkyLight(ChunkFrameEncoder.Snapshot snap, int[] surface, int minSurfaceY, int maxSurfaceY,
                      LevelChunkSection[] sections, SynthScratch pool) {
        // Both Vanilla SkyLightSectionStorage and Starlight treat omitted (null) sky layers strictly above
        // the highest stored sky section (topSection) as full sky light 15. Omit upper pure-air sections
        // to save 20-32 KiB raw per chunk while remaining 100% lighting-exact on Vanilla & Starlight clients.
        int worldMaxY = minY + (sectionCount << 4);
        snap.sky[sectionCount + 1] = maxSurfaceY >= worldMaxY ? FULL_SKY_LIGHT : null;
        int waterLightFloor = Math.max(minY, minSurfaceY - 15);
        int highestSkySection = -1;
        for (int i = 0; i < sectionCount; i++) {
            int secBottom = (minSectionY + i) << 4, secTop = secBottom + 15;
            if (secBottom >= maxSurfaceY) {
                snap.sky[i + 1] = null;
                continue;
            }
            if (secTop < waterLightFloor) {
                snap.sky[i + 1] = EMPTY_DARK_LIGHT;
                highestSkySection = i;
                continue;
            }
            LevelChunkSection sec = sections[i];
            boolean hasWater = sec != null && sec != solidStoneSection && !sec.hasOnlyAir() && sec.getStates().maybeHas(IS_WATER);
            if (secTop < minSurfaceY && !hasWater) {
                snap.sky[i + 1] = EMPTY_DARK_LIGHT;
                highestSkySection = i;
                continue;
            }

            int fullAirStartY = Math.min(16, Math.max(0, maxSurfaceY - secBottom));
            DataLayer layer = null;
            byte[] data = null;
            if (fullAirStartY < 16) {
                int split = fullAirStartY << 7;
                layer = pool.borrowSkyLayer(i, sectionCount, split);
                data = layer.getData();
                Arrays.fill(data, split, 2048, (byte) 0xFF);
            }
            if (!hasWater) {
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    for (int x = 0; x < 16; x++) {
                        int localStart = surface[row | x] - secBottom;
                        if (localStart < 0) localStart = 0;
                        if (localStart < fullAirStartY) {
                            if (data == null) {
                                layer = pool.borrowSkyLayer(i, sectionCount, 2048);
                                data = layer.getData();
                            }
                            fillSkyColumn15(data, row | x, localStart, fullAirStartY);
                        }
                    }
                }
            } else {
                boolean pureWater = !sec.getStates().maybeHas(NOT_WATER);
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    for (int x = 0; x < 16; x++) {
                        int col = row | x;
                        int sy = surface[col];
                        int localStart = sy - secBottom;
                        if (localStart < 0) localStart = 0;
                        if (localStart < fullAirStartY) {
                            if (data == null) {
                                layer = pool.borrowSkyLayer(i, sectionCount, 2048);
                                data = layer.getData();
                            }
                            fillSkyColumn15(data, col, localStart, fullAirStartY);
                        }
                        if (localStart > 0) {
                            int topLocal = Math.min(15, localStart - 1);
                            int depthAtTop = (sy - 1) - (secBottom + topLocal);
                            if (depthAtTop >= 0 && depthAtTop < 14
                                && (pureWater || sec.getBlockState(x, topLocal, z).getBlock() == Blocks.WATER)) {
                                if (data == null) {
                                    layer = pool.borrowSkyLayer(i, sectionCount, 2048);
                                    data = layer.getData();
                                }
                                for (int ly = topLocal; ly >= 0; ly--) {
                                    int light = 14 - ((sy - 1) - (secBottom + ly));
                                    if (light <= 0 || (!pureWater && sec.getBlockState(x, ly, z).getBlock() != Blocks.WATER)) break;
                                    layer.set(x, ly, z, light);
                                }
                            }
                        }
                    }
                }
            }
            if (layer == null) {
                layer = EMPTY_DARK_LIGHT;
            }
            snap.sky[i + 1] = layer;
            highestSkySection = i;
        }
        // If flat solid terrain ends exactly on a section boundary with zero partial sky layers above it,
        // EMPTY_DARK_LIGHT at highestSkySection already anchors topSection = highestSkySection + 1 (0 wire bytes).
        if (highestSkySection < 0 && maxSurfaceY > minY) {
            int anchor = Math.min(sectionCount - 1, Math.max(0, ((maxSurfaceY - 1) >> 4) - minSectionY));
            snap.sky[anchor + 1] = EMPTY_DARK_LIGHT;
        }
    }

    /** Direct nibble-array write of sky light 15 along Y=[startY, endY) with stride 128 bytes. */
    private static void fillSkyColumn15(byte[] data, int col, int startY, int endY) {
        byte mask = (col & 1) == 0 ? (byte) 0x0F : (byte) 0xF0;
        int colHalf = col >>> 1;
        for (int idx = (startY << 7) | colHalf, end = (endY << 7) | colHalf; idx < end; idx += 128) {
            data[idx] |= mask;
        }
    }

    private DataLayer ensureBlockLayer(ChunkFrameEncoder.Snapshot snap, int si, SynthScratch pool) {
        DataLayer layer = snap.block[si + 1];
        if (layer == null) {
            layer = pool.borrowBlockLayer(si, sectionCount);
            snap.block[si + 1] = layer;
        }
        return layer;
    }

    void fillBlockLight(int cx, int cz, ChunkFrameEncoder.Snapshot snap, SynthScratch pool) {
        LevelChunkSection[] sections = snap.sections;
        int[] queue = pool.lightQueue;
        int tail = 0, maxQ = queue.length;

        for (int si = 0; si < sectionCount; si++) {
            LevelChunkSection sec = sections[si];
            if (sec == null || sec == solidStoneSection || sec.hasOnlyAir()) continue;
            var states = sec.getStates();
            if (!states.maybeHas(LIGHT_EMITTER)) continue;

            if (!states.maybeHas(NON_FULL_LIGHT)) {
                Arrays.fill(ensureBlockLayer(snap, si, pool).getData(), (byte) 0xFF);
                if (si + 1 < sectionCount) {
                    for (int z = 0; z < 16 && tail < maxQ; z++)
                        for (int x = 0; x < 16 && tail < maxQ; x++)
                            if (canReceiveLightFrom(sections, si + 1, x, 0, z, 14))
                                queue[tail++] = packBfsEntry(DIR_NEG_Y, 15, si, 15, z, x);
                }
                if (si > 0) {
                    for (int z = 0; z < 16 && tail < maxQ; z++)
                        for (int x = 0; x < 16 && tail < maxQ; x++)
                            if (canReceiveLightFrom(sections, si - 1, x, 15, z, 14))
                                queue[tail++] = packBfsEntry(DIR_POS_Y, 15, si, 0, z, x);
                }
                continue;
            }

            DataLayer layer = snap.block[si + 1];
            for (int ly = 0; ly < 16; ly++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int emit = sec.getBlockState(x, ly, z).getLightEmission();
                        if (emit <= 0) continue;
                        if (layer == null) layer = ensureBlockLayer(snap, si, pool);
                        if (emit > layer.get(x, ly, z)) {
                            layer.set(x, ly, z, emit);
                            if (emit > 1 && tail < maxQ && hasDarkerTransparentNeighbor(sections, si, x, ly, z, emit - 1)) {
                                queue[tail++] = packBfsEntry(DIR_NONE, emit, si, ly, z, x);
                            }
                        }
                    }
                }
            }
        }

        if (!pool.neighborsProbed || pool.neighborHasLightHalo) {
            tail = borderIndex.seedBlockLightFromNeighbors(level, topology, cx, cz, snap, solidStoneSection, sectionCount, queue, tail, maxQ, pool);
        }
        if (tail > 0) runBlockLightBfs(snap, sections, queue, tail, maxQ, pool);
    }

    private void runBlockLightBfs(ChunkFrameEncoder.Snapshot snap, LevelChunkSection[] sections,
                                  int[] queue, int tail, int maxQ, SynthScratch pool) {
        int head = 0;
        while (head < tail) {
            int entry = queue[head++];
            int skipDir = (entry >>> 22) & 7, nextLevel = ((entry >>> 18) & 15) - 1;
            if (nextLevel <= 0) continue;
            int si = (entry >>> 12) & 63, ly = (entry >>> 8) & 15, z = (entry >>> 4) & 15, x = entry & 15;

            if (skipDir != DIR_NEG_X && x > 0) tail = trySpread(snap, sections, queue, tail, maxQ, pool, si, x - 1, ly, z, nextLevel, DIR_POS_X);
            if (skipDir != DIR_POS_X && x < 15) tail = trySpread(snap, sections, queue, tail, maxQ, pool, si, x + 1, ly, z, nextLevel, DIR_NEG_X);
            if (skipDir != DIR_NEG_Z && z > 0) tail = trySpread(snap, sections, queue, tail, maxQ, pool, si, x, ly, z - 1, nextLevel, DIR_POS_Z);
            if (skipDir != DIR_POS_Z && z < 15) tail = trySpread(snap, sections, queue, tail, maxQ, pool, si, x, ly, z + 1, nextLevel, DIR_NEG_Z);
            if (skipDir != DIR_NEG_Y) {
                if (ly > 0) tail = trySpread(snap, sections, queue, tail, maxQ, pool, si, x, ly - 1, z, nextLevel, DIR_POS_Y);
                else if (si > 0) tail = trySpread(snap, sections, queue, tail, maxQ, pool, si - 1, x, 15, z, nextLevel, DIR_POS_Y);
            }
            if (skipDir != DIR_POS_Y) {
                if (ly < 15) tail = trySpread(snap, sections, queue, tail, maxQ, pool, si, x, ly + 1, z, nextLevel, DIR_NEG_Y);
                else if (si + 1 < sectionCount) tail = trySpread(snap, sections, queue, tail, maxQ, pool, si + 1, x, 0, z, nextLevel, DIR_NEG_Y);
            }
        }
    }

    private boolean canReceiveLightFrom(LevelChunkSection[] sections, int si, int x, int ly, int z, int nextLevel) {
        LevelChunkSection sec = sections[si];
        if (sec == solidStoneSection) return false;
        if (sec == null || sec.hasOnlyAir()) return true;
        BlockState st = sec.getBlockState(x, ly, z);
        return !st.canOcclude() && st.getLightEmission() < nextLevel;
    }

    private boolean hasDarkerTransparentNeighbor(LevelChunkSection[] sections, int si, int x, int ly, int z, int next) {
        if (ly < 15 ? canReceiveLightFrom(sections, si, x, ly + 1, z, next)
            : (si + 1 < sectionCount && canReceiveLightFrom(sections, si + 1, x, 0, z, next))) return true;
        if (ly > 0 ? canReceiveLightFrom(sections, si, x, ly - 1, z, next)
            : (si > 0 && canReceiveLightFrom(sections, si - 1, x, 15, z, next))) return true;
        return (x > 0 && canReceiveLightFrom(sections, si, x - 1, ly, z, next))
            || (x < 15 && canReceiveLightFrom(sections, si, x + 1, ly, z, next))
            || (z > 0 && canReceiveLightFrom(sections, si, x, ly, z - 1, next))
            || (z < 15 && canReceiveLightFrom(sections, si, x, ly, z + 1, next));
    }

    private int trySpread(ChunkFrameEncoder.Snapshot snap, LevelChunkSection[] sections, int[] queue,
                          int tail, int maxQ, SynthScratch pool, int si, int x, int ly, int z, int nextLevel, int skipDir) {
        LevelChunkSection sec = sections[si];
        if (sec == solidStoneSection) return tail;
        if (sec != null && !sec.hasOnlyAir() && sec.getBlockState(x, ly, z).canOcclude()) return tail;
        DataLayer layer = snap.block[si + 1];
        if (layer == null) layer = ensureBlockLayer(snap, si, pool);
        else if (layer.get(x, ly, z) >= nextLevel) return tail;
        layer.set(x, ly, z, nextLevel);
        if (nextLevel > 1 && tail < maxQ) queue[tail++] = packBfsEntry(skipDir, nextLevel, si, ly, z, x);
        return tail;
    }

    private static DataLayer createFullSkyLayer() {
        byte[] bytes = new byte[2048];
        Arrays.fill(bytes, (byte) 0xFF);
        return new DataLayer(bytes);
    }
}
