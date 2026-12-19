package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.function.Predicate;

/**
 * Unified synthetic sky-light and block-light synthesizer for both {@link LevelChunkSection}-based
 * and flat {@code byte[]}-based pipelines, sharing direct nibble-array fills, pooled {@link DataLayer}s,
 * exact upper SkyLight culling, and neighbor halo BFS seeding.
 */
final class SyntheticLighting {
    private static final DataLayer FULL_SKY_LIGHT = createFullSkyLayer();
    private static final byte[] FULL_SKY_BYTES = FULL_SKY_LIGHT.getData();
    private static final DataLayer EMPTY_DARK_LIGHT = new DataLayer();
    private static final Predicate<BlockState> LIGHT_EMITTER = s -> s.getLightEmission() > 0;
    private static final Predicate<BlockState> NON_FULL_LIGHT = s -> s.getLightEmission() < 15;
    private static final Predicate<BlockState> IS_WATER = s -> s.getBlock() == Blocks.WATER;
    private static final Predicate<BlockState> NOT_WATER = s -> s.getBlock() != Blocks.WATER;

    static final int DIR_NONE = 0, DIR_NEG_X = 1, DIR_POS_X = 2, DIR_NEG_Z = 3, DIR_POS_Z = 4, DIR_NEG_Y = 5, DIR_POS_Y = 6;

    /** Reusable wire-ready light target for {@link FlatChunkCompiler} (zero per-chunk allocation). */
    static final class FlatLightBuffer {
        final BitSet skyMask = new BitSet();
        final BitSet blockMask = new BitSet();
        final BitSet darkSky = new BitSet();
        final BitSet darkBlock = new BitSet();
        final ArrayList<byte[]> skyLayers = new ArrayList<>(32);
        final ArrayList<byte[]> blockLayers = new ArrayList<>(32);
        DataLayer[] blockLayerRefs = new DataLayer[64];

        void reset() {
            skyMask.clear();
            blockMask.clear();
            darkSky.clear();
            darkBlock.clear();
            skyLayers.clear();
            blockLayers.clear();
        }
    }

    /** Single source of truth for block-light BFS queue entry bit-packing (shared with {@link ChunkBorderIndex}). */
    static int packBfsEntry(int skipDir, int level, int si, int ly, int z, int x) {
        return (skipDir << 22) | (level << 18) | (si << 12) | (ly << 8) | (z << 4) | x;
    }

    private final ServerLevel level;
    private final ChunkBorderIndex borderIndex;
    private final LevelChunkSection solidStoneSection;
    private final int minY, minSectionY, sectionCount;

    SyntheticLighting(ServerLevel level, ChunkBorderIndex borderIndex,
                      LevelChunkSection solidStoneSection, int minY, int minSectionY, int sectionCount) {
        this.level = level;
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

        if (!pool.neighborsProbed) {
            borderIndex.probeLightNeighborsFast(level, cx, cz, pool);
        }
        if (pool.neighborHasLightHalo && tail < maxQ) {
            tail = seedSectionNeighbor(pool, ChunkBorderIndex.DIR_N, ChunkBorderIndex.DIR_S, true, 15, 0, DIR_NEG_Z, snap, queue, tail, maxQ);
            tail = seedSectionNeighbor(pool, ChunkBorderIndex.DIR_S, ChunkBorderIndex.DIR_N, true, 0, 15, DIR_POS_Z, snap, queue, tail, maxQ);
            tail = seedSectionNeighbor(pool, ChunkBorderIndex.DIR_W, ChunkBorderIndex.DIR_E, false, 15, 0, DIR_NEG_X, snap, queue, tail, maxQ);
            tail = seedSectionNeighbor(pool, ChunkBorderIndex.DIR_E, ChunkBorderIndex.DIR_W, false, 0, 15, DIR_POS_X, snap, queue, tail, maxQ);
        }
        if (tail > 0) runBlockLightBfs(snap, sections, queue, tail, maxQ, pool);
    }

    private int seedSectionNeighbor(
        SynthScratch sc, int dir, int neighborFace, boolean scanX, int nFixed, int ourFixed, int skipDir,
        ChunkFrameEncoder.Snapshot snap, int[] queue, int tail, int maxQ
    ) {
        if (tail >= maxQ) return tail;
        LevelChunk real = sc.realNeighbors[dir];
        if (real != null) {
            var blockNibbles = NmsBridge.INSTANCE.blockNibbles(real);
            if (blockNibbles == null) return tail;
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
                            tail = injectSectionSeed(snap, ourSec, ourNonAir, si, scanX ? u : ourFixed, ly, scanX ? ourFixed : u,
                                nLvl - 1, skipDir, queue, tail, maxQ, sc);
                        }
                    }
                }
            }
            return tail;
        }
        ChunkBorderIndex.BorderSummary summary = sc.synthNeighbors[dir];
        if (summary == null || !summary.hasLightHalo()) return tail;
        int[] halo = summary.lightOnFace(neighborFace);
        if (halo == null) return tail;
        for (int i = 0; i < halo.length && tail < maxQ; i++) {
            int packed = halo[i];
            int si = packed >>> 12;
            if (si < 0 || si >= sectionCount) continue;
            LevelChunkSection ourSec = snap.sections[si];
            if (ourSec == solidStoneSection) continue;
            int ly = (packed >>> 8) & 15, u = (packed >>> 4) & 15, nextLvl = (packed & 15) - 1;
            if (nextLvl <= 0) continue;
            boolean ourNonAir = ourSec != null && !ourSec.hasOnlyAir();
            tail = injectSectionSeed(snap, ourSec, ourNonAir, si, scanX ? u : ourFixed, ly, scanX ? ourFixed : u,
                nextLvl, skipDir, queue, tail, maxQ, sc);
        }
        return tail;
    }

    private int injectSectionSeed(
        ChunkFrameEncoder.Snapshot snap, LevelChunkSection ourSec, boolean ourNonAir,
        int si, int x, int ly, int z, int nextLvl, int skipDir,
        int[] queue, int tail, int maxQ, SynthScratch pool
    ) {
        if (ourNonAir && ourSec.getBlockState(x, ly, z).canOcclude()) return tail;
        DataLayer dl = ensureBlockLayer(snap, si, pool);
        if (nextLvl > dl.get(x, ly, z)) {
            dl.set(x, ly, z, nextLvl);
            if (nextLvl > 1 && tail < maxQ) queue[tail++] = packBfsEntry(skipDir, nextLvl, si, ly, z, x);
        }
        return tail;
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

    // ==================== Flat Columnar Grid Lighting ====================

    void fillFlatSkyLight(
        FlatLightBuffer out, SynthScratch pool, byte[] mat, int bandMinY, int bandTopY,
        int[] surfaceY, int minSurfaceY, int maxSurfaceY, int collapseBelowSec,
        boolean[] secHasWater, int waterMatId
    ) {
        int worldTopY = minY + (sectionCount << 4);
        if (maxSurfaceY >= worldTopY) {
            out.skyMask.set(sectionCount + 1);
            out.skyLayers.add(FULL_SKY_BYTES);
        }
        int waterLightFloor = Math.max(minY, minSurfaceY - 15);
        int highestSkySection = -1;
        for (int i = 0; i < sectionCount; i++) {
            int secBottom = (minSectionY + i) << 4;
            int secTop = secBottom + 15;
            if (secBottom >= maxSurfaceY) continue;
            if (secTop < waterLightFloor) {
                out.darkSky.set(i + 1);
                highestSkySection = i;
                continue;
            }
            boolean hasWater = i >= collapseBelowSec && secBottom >= bandMinY && secBottom < bandTopY && secHasWater[i];
            if (secTop < minSurfaceY && !hasWater) {
                out.darkSky.set(i + 1);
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
                        int localStart = surfaceY[row | x] - secBottom;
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
                int secOff = (secBottom - bandMinY) << 8;
                for (int z = 0; z < 16; z++) {
                    int row = z << 4;
                    for (int x = 0; x < 16; x++) {
                        int col = row | x;
                        int sy = surfaceY[col];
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
                                && (mat[secOff | (topLocal << 8) | col] & 0xFF) == waterMatId) {
                                if (data == null) {
                                    layer = pool.borrowSkyLayer(i, sectionCount, 2048);
                                    data = layer.getData();
                                }
                                for (int ly = topLocal; ly >= 0; ly--) {
                                    int light = 14 - ((sy - 1) - (secBottom + ly));
                                    if (light <= 0 || (mat[secOff | (ly << 8) | col] & 0xFF) != waterMatId) break;
                                    layer.set(x, ly, z, light);
                                }
                            }
                        }
                    }
                }
            }
            if (layer == null) out.darkSky.set(i + 1);
            else { out.skyMask.set(i + 1); out.skyLayers.add(layer.getData()); }
            highestSkySection = i;
        }
        if (highestSkySection < 0 && maxSurfaceY > minY) {
            int anchor = Math.min(sectionCount - 1, Math.max(0, ((maxSurfaceY - 1) >> 4) - minSectionY));
            out.darkSky.set(anchor + 1);
        }
    }

    DataLayer[] fillFlatBlockLight(
        FlatLightBuffer out, SynthScratch pool, byte[] mat, int bandMinY, int bandTopY,
        int collapseBelowSec, boolean anyEmitter, byte[] emitTable, boolean[] isOccluding
    ) {
        if (out.blockLayerRefs.length < sectionCount + 2) out.blockLayerRefs = new DataLayer[sectionCount + 2];
        DataLayer[] layers = out.blockLayerRefs;
        Arrays.fill(layers, 0, sectionCount + 2, null);
        int[] queue = pool.lightQueue;
        int tail = 0, maxQ = queue.length;

        if (anyEmitter) {
            for (int si = Math.max(0, collapseBelowSec); si < sectionCount && tail < maxQ; si++) {
                int secBottom = (minSectionY + si) << 4;
                if (secBottom < bandMinY || secBottom >= bandTopY) continue;
                int secOff = (secBottom - bandMinY) << 8;
                for (int i = 0; i < 4096 && tail < maxQ; i++) {
                    int emit = emitTable[mat[secOff + i] & 0xFF] & 0xFF;
                    if (emit <= 0) continue;
                    int ly = i >>> 8, z = (i >>> 4) & 15, x = i & 15;
                    DataLayer dl = ensureFlatBlockLayer(layers, si, pool);
                    if (emit > dl.get(x, ly, z)) {
                        dl.set(x, ly, z, emit);
                        if (emit > 1) queue[tail++] = packBfsEntry(DIR_NONE, emit, si, ly, z, x);
                    }
                }
            }
        }

        if (pool.neighborHasLightHalo && tail < maxQ) {
            tail = seedFlatNeighbor(isOccluding, pool, layers, ChunkBorderIndex.DIR_N, ChunkBorderIndex.DIR_S, true, 15, 0, DIR_NEG_Z, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ);
            tail = seedFlatNeighbor(isOccluding, pool, layers, ChunkBorderIndex.DIR_S, ChunkBorderIndex.DIR_N, true, 0, 15, DIR_POS_Z, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ);
            tail = seedFlatNeighbor(isOccluding, pool, layers, ChunkBorderIndex.DIR_W, ChunkBorderIndex.DIR_E, false, 15, 0, DIR_NEG_X, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ);
            tail = seedFlatNeighbor(isOccluding, pool, layers, ChunkBorderIndex.DIR_E, ChunkBorderIndex.DIR_W, false, 0, 15, DIR_POS_X, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ);
        }

        int head = 0;
        while (head < tail) {
            int entry = queue[head++];
            int skipDir = (entry >>> 22) & 7, nextLevel = ((entry >>> 18) & 15) - 1;
            if (nextLevel <= 0) continue;
            int si = (entry >>> 12) & 63, ly = (entry >>> 8) & 15, z = (entry >>> 4) & 15, x = entry & 15;
            if (skipDir != DIR_NEG_X && x > 0) tail = trySpreadFlat(isOccluding, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x - 1, ly, z, nextLevel, DIR_POS_X);
            if (skipDir != DIR_POS_X && x < 15) tail = trySpreadFlat(isOccluding, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x + 1, ly, z, nextLevel, DIR_NEG_X);
            if (skipDir != DIR_NEG_Z && z > 0) tail = trySpreadFlat(isOccluding, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x, ly, z - 1, nextLevel, DIR_POS_Z);
            if (skipDir != DIR_POS_Z && z < 15) tail = trySpreadFlat(isOccluding, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x, ly, z + 1, nextLevel, DIR_NEG_Z);
            if (skipDir != DIR_NEG_Y) {
                if (ly > 0) tail = trySpreadFlat(isOccluding, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x, ly - 1, z, nextLevel, DIR_POS_Y);
                else if (si > 0) tail = trySpreadFlat(isOccluding, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si - 1, x, 15, z, nextLevel, DIR_POS_Y);
            }
            if (skipDir != DIR_POS_Y) {
                if (ly < 15) tail = trySpreadFlat(isOccluding, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si, x, ly + 1, z, nextLevel, DIR_NEG_Y);
                else if (si + 1 < sectionCount) tail = trySpreadFlat(isOccluding, pool, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ, si + 1, x, 0, z, nextLevel, DIR_NEG_Y);
            }
        }

        boolean any = false;
        for (int i = 0; i < sectionCount + 2; i++) {
            DataLayer dl = layers[i];
            if (dl != null) {
                out.blockMask.set(i);
                out.blockLayers.add(dl.getData());
                any = true;
            }
        }
        return any ? layers : null;
    }

    private int seedFlatNeighbor(
        boolean[] isOccluding, SynthScratch sc, DataLayer[] layers,
        int dir, int neighborFace, boolean scanX, int nFixed, int ourFixed, int skipDir,
        byte[] mat, int bandMinY, int bandTopY, int collapseBelowSec,
        int[] queue, int tail, int maxQ
    ) {
        if (tail >= maxQ) return tail;
        LevelChunk real = sc.realNeighbors[dir];
        if (real != null) {
            var nibbles = NmsBridge.INSTANCE.blockNibbles(real);
            if (nibbles == null) return tail;
            for (int si = Math.max(0, collapseBelowSec); si < sectionCount && tail < maxQ; si++) {
                int idx = si + 1;
                if (idx >= nibbles.length) continue;
                var swmr = nibbles[idx];
                if (swmr == null || swmr.isNullNibbleVisible()) continue;
                for (int ly = 0; ly < 16 && tail < maxQ; ly++) {
                    for (int u = 0; u < 16 && tail < maxQ; u++) {
                        int nLvl = scanX ? swmr.getVisible(u, ly, nFixed) : swmr.getVisible(nFixed, ly, u);
                        if (nLvl >= 2) {
                            tail = trySpreadFlat(isOccluding, sc, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ,
                                si, scanX ? u : ourFixed, ly, scanX ? ourFixed : u, nLvl - 1, skipDir);
                        }
                    }
                }
            }
            return tail;
        }
        ChunkBorderIndex.BorderSummary summary = sc.synthNeighbors[dir];
        if (summary == null || !summary.hasLightHalo()) return tail;
        int[] halo = summary.lightOnFace(neighborFace);
        if (halo == null) return tail;
        for (int i = 0; i < halo.length && tail < maxQ; i++) {
            int packed = halo[i];
            int si = packed >>> 12;
            if (si < collapseBelowSec || si >= sectionCount) continue;
            int ly = (packed >>> 8) & 15;
            int u = (packed >>> 4) & 15;
            int nextLvl = (packed & 15) - 1;
            if (nextLvl <= 0) continue;
            tail = trySpreadFlat(isOccluding, sc, layers, mat, bandMinY, bandTopY, collapseBelowSec, queue, tail, maxQ,
                si, scanX ? u : ourFixed, ly, scanX ? ourFixed : u, nextLvl, skipDir);
        }
        return tail;
    }

    private int trySpreadFlat(
        boolean[] isOccluding, SynthScratch pool, DataLayer[] layers,
        byte[] mat, int bandMinY, int bandTopY, int collapseBelowSec,
        int[] queue, int tail, int maxQ,
        int si, int x, int ly, int z, int nextLevel, int skipDir
    ) {
        if (si < collapseBelowSec) return tail;
        int wy = ((minSectionY + si) << 4) + ly;
        if (wy >= bandMinY && wy < bandTopY) {
            if (isOccluding[mat[((wy - bandMinY) << 8) | (z << 4) | x] & 0xFF]) return tail;
        }
        DataLayer dl = ensureFlatBlockLayer(layers, si, pool);
        if (dl.get(x, ly, z) >= nextLevel) return tail;
        dl.set(x, ly, z, nextLevel);
        if (nextLevel > 1 && tail < maxQ) {
            queue[tail++] = packBfsEntry(skipDir, nextLevel, si, ly, z, x);
        }
        return tail;
    }

    private DataLayer ensureFlatBlockLayer(DataLayer[] layers, int si, SynthScratch pool) {
        DataLayer dl = layers[si + 1];
        if (dl == null) {
            dl = pool.borrowBlockLayer(si, sectionCount);
            layers[si + 1] = dl;
        }
        return dl;
    }

    private static DataLayer createFullSkyLayer() {
        byte[] bytes = new byte[2048];
        Arrays.fill(bytes, (byte) 0xFF);
        return new DataLayer(bytes);
    }
}
