package dev.skyhorizons.chunk.synth;

import dev.skyhorizons.chunk.SkyChunkEncoder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.Arrays;
import java.util.function.Predicate;

/**
 * Fast synthetic sky-light and block-light synthesizer for off-engine horizon chunks.
 *
 * <p>Uses pooled {@link ChunkSynthesizer.Scratch} {@link DataLayer}s, single-pass sky-light fill, water-free
 * loop hoisting, Starlight-style full-emitter shortcuts (Nether lava seas), and cross-chunk
 * neighbor light halo seeding from {@link ChunkBorderIndex}.
 */
final class SyntheticLighting {
    private static final DataLayer FULL_SKY_LIGHT = createFullSkyLayer();
    private static final Predicate<BlockState> LIGHT_EMITTER = state -> state.getLightEmission() > 0;
    private static final Predicate<BlockState> NON_FULL_LIGHT = state -> state.getLightEmission() < 15;
    private static final Predicate<BlockState> IS_WATER = state -> state.getBlock() == Blocks.WATER;
    private static final Predicate<BlockState> NOT_WATER = state -> state.getBlock() != Blocks.WATER;

    private static final int DIR_NONE = 0;
    private static final int DIR_NEG_X = 1;
    private static final int DIR_POS_X = 2;
    private static final int DIR_NEG_Z = 3;
    private static final int DIR_POS_Z = 4;
    private static final int DIR_NEG_Y = 5;
    private static final int DIR_POS_Y = 6;

    private final ServerLevel level;
    private final WorldModel model;
    private final ChunkBorderIndex borderIndex;
    private final LevelChunkSection solidStoneSection;
    private final int minY;
    private final int minSectionY;
    private final int sectionCount;

    SyntheticLighting(
        ServerLevel level,
        WorldModel model,
        ChunkBorderIndex borderIndex,
        LevelChunkSection solidStoneSection,
        int minY,
        int minSectionY,
        int sectionCount
    ) {
        this.level = level;
        this.model = model;
        this.borderIndex = borderIndex;
        this.solidStoneSection = solidStoneSection;
        this.minY = minY;
        this.minSectionY = minSectionY;
        this.sectionCount = sectionCount;
    }

    void fillSkyLight(
        SkyChunkEncoder.Snapshot snap,
        int[] surface,
        int minSurfaceY,
        int maxSurfaceY,
        LevelChunkSection[] sections
    ) {
        fillSkyLight(snap, surface, minSurfaceY, maxSurfaceY, sections, null);
    }

    void fillSkyLight(
        SkyChunkEncoder.Snapshot snap,
        int[] surface,
        int minSurfaceY,
        int maxSurfaceY,
        LevelChunkSection[] sections,
        ChunkSynthesizer.Scratch pool
    ) {
        snap.sky[sectionCount + 1] = FULL_SKY_LIGHT;
        int waterLightFloor = Math.max(minY, minSurfaceY - 15);

        for (int i = 0; i < sectionCount; i++) {
            int secBottom = (minSectionY + i) << 4;
            int secTop = secBottom + 15;
            if (secBottom >= maxSurfaceY) {
                snap.sky[i + 1] = FULL_SKY_LIGHT;
            } else if (secTop < waterLightFloor) {
                snap.sky[i + 1] = null;
            } else {
                LevelChunkSection sec = sections[i];
                boolean sectionHasWater = sec != null && sec != solidStoneSection && !sec.hasOnlyAir()
                    && sec.getStates().maybeHas(IS_WATER);
                if (secTop < minSurfaceY && !sectionHasWater) {
                    snap.sky[i + 1] = null;
                    continue;
                }
                int fullAirStartY = Math.min(16, Math.max(0, maxSurfaceY - secBottom));
                DataLayer layer = null;
                if (fullAirStartY < 16) {
                    int split = fullAirStartY << 7;
                    layer = pool != null ? pool.borrowSkyLayer(i, sectionCount, split) : new DataLayer();
                    Arrays.fill(layer.getData(), split, 2048, (byte) 0xFF);
                }
                if (!sectionHasWater) {
                    for (int z = 0; z < 16; z++) {
                        int row = z << 4;
                        for (int x = 0; x < 16; x++) {
                            int localStart = surface[row | x] - secBottom;
                            if (localStart < 0) localStart = 0;
                            if (localStart < fullAirStartY) {
                                if (layer == null) layer = pool != null ? pool.borrowSkyLayer(i, sectionCount, 2048) : new DataLayer();
                                for (int ly = localStart; ly < fullAirStartY; ly++) {
                                    layer.set(x, ly, z, 15);
                                }
                            }
                        }
                    }
                } else {
                    boolean pureWater = !sec.getStates().maybeHas(NOT_WATER);
                    for (int z = 0; z < 16; z++) {
                        int row = z << 4;
                        for (int x = 0; x < 16; x++) {
                            int sy = surface[row | x];
                            int localStart = sy - secBottom;
                            if (localStart < 0) localStart = 0;
                            if (localStart < fullAirStartY) {
                                if (layer == null) layer = pool != null ? pool.borrowSkyLayer(i, sectionCount, 2048) : new DataLayer();
                                for (int ly = localStart; ly < fullAirStartY; ly++) {
                                    layer.set(x, ly, z, 15);
                                }
                            }
                            if (localStart > 0) {
                                int topLocal = Math.min(15, localStart - 1);
                                int depthAtTop = (sy - 1) - (secBottom + topLocal);
                                if (depthAtTop >= 0 && depthAtTop < 14
                                    && (pureWater || sec.getBlockState(x, topLocal, z).getBlock() == Blocks.WATER)) {
                                    if (layer == null) layer = pool != null ? pool.borrowSkyLayer(i, sectionCount, 2048) : new DataLayer();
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
                snap.sky[i + 1] = layer;
            }
        }
    }

    /**
     * Local + cross-chunk block-light diffusion: seeds self-luminous blocks inside this chunk,
     * then pulls cross-chunk boundary halos from real loaded neighbors (via Starlight's lock-free
     * {@code SWMRNibbleArray#getVisible}) and synthetic neighbors in {@link ChunkBorderIndex}.
     */
    void fillBlockLight(int cx, int cz, SkyChunkEncoder.Snapshot snap, int[] queue, ChunkSynthesizer.Scratch pool) {
        LevelChunkSection[] sections = snap.sections;
        int tail = 0;
        int maxQ = queue.length;

        for (int si = 0; si < sectionCount; si++) {
            LevelChunkSection sec = sections[si];
            if (sec == null || sec == solidStoneSection || sec.hasOnlyAir()) continue;
            var states = sec.getStates();
            if (!states.maybeHas(LIGHT_EMITTER)) continue;

            if (!states.maybeHas(NON_FULL_LIGHT)) {
                DataLayer layer = snap.block[si + 1];
                if (layer == null) {
                    layer = pool != null ? pool.borrowBlockLayer(si, sectionCount) : new DataLayer();
                    snap.block[si + 1] = layer;
                }
                Arrays.fill(layer.getData(), (byte) 0xFF);
                if (si + 1 < sectionCount) {
                    for (int z = 0; z < 16 && tail < maxQ; z++) {
                        for (int x = 0; x < 16 && tail < maxQ; x++) {
                            if (canReceiveLightFrom(sections, si + 1, x, 0, z, 14)) {
                                queue[tail++] = (DIR_NEG_Y << 22) | (15 << 18) | (si << 12) | (15 << 8) | (z << 4) | x;
                            }
                        }
                    }
                }
                if (si > 0) {
                    for (int z = 0; z < 16 && tail < maxQ; z++) {
                        for (int x = 0; x < 16 && tail < maxQ; x++) {
                            if (canReceiveLightFrom(sections, si - 1, x, 15, z, 14)) {
                                queue[tail++] = (DIR_POS_Y << 22) | (15 << 18) | (si << 12) | (z << 4) | x;
                            }
                        }
                    }
                }
                continue;
            }

            DataLayer layer = snap.block[si + 1];
            for (int ly = 0; ly < 16; ly++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int emit = sec.getBlockState(x, ly, z).getLightEmission();
                        if (emit <= 0) continue;
                        if (layer == null) {
                            layer = pool != null ? pool.borrowBlockLayer(si, sectionCount) : new DataLayer();
                            snap.block[si + 1] = layer;
                        }
                        if (emit > layer.get(x, ly, z)) {
                            layer.set(x, ly, z, emit);
                            if (emit > 1 && tail < maxQ && hasDarkerTransparentNeighbor(sections, si, x, ly, z, emit)) {
                                queue[tail++] = (DIR_NONE << 22) | (emit << 18) | (si << 12) | (ly << 8) | (z << 4) | x;
                            }
                        }
                    }
                }
            }
        }

        tail = borderIndex.seedBlockLightFromNeighbors(
            level, model, cx, cz, snap, solidStoneSection, sectionCount, queue, tail, maxQ
        );

        if (tail > 0) {
            runBlockLightBfs(snap, sections, queue, tail, maxQ, pool);
        }
    }

    private void runBlockLightBfs(
        SkyChunkEncoder.Snapshot snap, LevelChunkSection[] sections, int[] queue, int tail, int maxQ, ChunkSynthesizer.Scratch pool
    ) {
        int head = 0;
        while (head < tail) {
            int entry = queue[head++];
            int skipDir = (entry >>> 22) & 7;
            int nextLevel = ((entry >>> 18) & 15) - 1;
            if (nextLevel <= 0) continue;
            int si = (entry >>> 12) & 63;
            int ly = (entry >>> 8) & 15;
            int z = (entry >>> 4) & 15;
            int x = entry & 15;

            if (skipDir != DIR_NEG_X && x > 0)
                tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x - 1, ly, z, nextLevel, DIR_POS_X);
            if (skipDir != DIR_POS_X && x < 15)
                tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x + 1, ly, z, nextLevel, DIR_NEG_X);
            if (skipDir != DIR_NEG_Z && z > 0)
                tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x, ly, z - 1, nextLevel, DIR_POS_Z);
            if (skipDir != DIR_POS_Z && z < 15)
                tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x, ly, z + 1, nextLevel, DIR_NEG_Z);
            if (skipDir != DIR_NEG_Y) {
                if (ly > 0) tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x, ly - 1, z, nextLevel, DIR_POS_Y);
                else if (si > 0) tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si - 1, x, 15, z, nextLevel, DIR_POS_Y);
            }
            if (skipDir != DIR_POS_Y) {
                if (ly < 15) tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si, x, ly + 1, z, nextLevel, DIR_NEG_Y);
                else if (si + 1 < sectionCount) tail = trySpreadBlockLight(snap, sections, queue, tail, maxQ, pool, si + 1, x, 0, z, nextLevel, DIR_NEG_Y);
            }
        }
    }

    private boolean canReceiveLightFrom(LevelChunkSection[] sections, int si, int x, int ly, int z, int nextLevel) {
        LevelChunkSection sec = sections[si];
        if (sec == solidStoneSection) return false;
        if (sec == null || sec.hasOnlyAir()) return true;
        BlockState st = sec.getBlockState(x, ly, z);
        if (st.isAir()) return true;
        return !st.canOcclude() && st.getLightEmission() < nextLevel;
    }

    private boolean hasDarkerTransparentNeighbor(LevelChunkSection[] sections, int si, int x, int ly, int z, int emit) {
        int next = emit - 1;
        if (ly < 15) {
            if (canReceiveLightFrom(sections, si, x, ly + 1, z, next)) return true;
        } else if (si + 1 < sectionCount && canReceiveLightFrom(sections, si + 1, x, 0, z, next)) {
            return true;
        }
        if (ly > 0) {
            if (canReceiveLightFrom(sections, si, x, ly - 1, z, next)) return true;
        } else if (si > 0 && canReceiveLightFrom(sections, si - 1, x, 15, z, next)) {
            return true;
        }
        if (x > 0 && canReceiveLightFrom(sections, si, x - 1, ly, z, next)) return true;
        if (x < 15 && canReceiveLightFrom(sections, si, x + 1, ly, z, next)) return true;
        if (z > 0 && canReceiveLightFrom(sections, si, x, ly, z - 1, next)) return true;
        return z < 15 && canReceiveLightFrom(sections, si, x, ly, z + 1, next);
    }

    private int trySpreadBlockLight(
        SkyChunkEncoder.Snapshot snap,
        LevelChunkSection[] sections,
        int[] queue, int tail, int maxQ, ChunkSynthesizer.Scratch pool,
        int si, int x, int ly, int z, int nextLevel, int skipDir
    ) {
        LevelChunkSection sec = sections[si];
        if (sec == solidStoneSection) return tail;
        if (sec != null && !sec.hasOnlyAir()) {
            BlockState st = sec.getBlockState(x, ly, z);
            if (!st.isAir() && st.canOcclude()) return tail;
        }
        DataLayer layer = snap.block[si + 1];
        if (layer == null) {
            layer = pool != null ? pool.borrowBlockLayer(si, sectionCount) : new DataLayer();
            snap.block[si + 1] = layer;
        } else if (layer.get(x, ly, z) >= nextLevel) {
            return tail;
        }
        layer.set(x, ly, z, nextLevel);
        if (nextLevel > 1 && tail < maxQ) {
            queue[tail++] = (skipDir << 22) | (nextLevel << 18) | (si << 12) | (ly << 8) | (z << 4) | x;
        }
        return tail;
    }

    private static DataLayer createFullSkyLayer() {
        byte[] bytes = new byte[2048];
        Arrays.fill(bytes, (byte) 0xFF);
        return new DataLayer(bytes);
    }
}
