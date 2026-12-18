package dev.skyhorizons.synth;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ExpiringLongMap;
import dev.skyhorizons.core.LongCooldownMap;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/**
 * Underground visibility oracle & wavefront portal propagation index (L0 + L1A + L1B).
 * Backed by {@link ExpiringLongMap} and {@link NmsBridge}.
 */
public final class UndergroundWavefront {
    private static final long HINT_TTL_NS = 120_000_000_000L;
    private static final int MAX_HINTS = 1024;
    private static final int MAX_PORTAL_DEDUP = 2048;
    private static final long PORTAL_SCAN_DEDUP_NS = 15_000_000_000L;
    private static final int MAX_WAVEFRONT_HOPS = 6;
    private static final int UNDERGROUND_DEPTH_MARGIN = 12;
    private static final int PORTAL_AIR_MIN_CELLS = 24;
    private static final int PORTAL_MIN_SPAN_H = 4;
    private static final int PORTAL_MIN_SPAN_V = 4;
    private static final Predicate<BlockState> IS_AIR = BlockState::isAir;

    public record Hint(int minY, int maxY, List<StructureStart> starts, int hop, int dirX, int dirZ, long expiresAtNs) {
        Hint merge(Hint other) {
            int nMin = Math.min(this.minY, other.minY);
            int nMax = Math.max(this.maxY, other.maxY);
            List<StructureStart> mergedStarts = this.starts;
            if (other.starts != null && !other.starts.isEmpty()) {
                if (mergedStarts == null || mergedStarts.isEmpty()) {
                    mergedStarts = List.copyOf(other.starts);
                } else {
                    ArrayList<StructureStart> combined = new ArrayList<>(mergedStarts.size() + other.starts.size());
                    combined.addAll(mergedStarts);
                    for (StructureStart s : other.starts) {
                        if (!combined.contains(s)) combined.add(s);
                    }
                    mergedStarts = List.copyOf(combined);
                }
            }
            int bestHop = Math.min(this.hop, other.hop);
            boolean hasDir = this.dirX != 0 || this.dirZ != 0;
            int bestDx = hasDir ? this.dirX : other.dirX;
            int bestDz = hasDir ? this.dirZ : other.dirZ;
            return new Hint(nMin, nMax, mergedStarts, bestHop, bestDx, bestDz, Math.max(this.expiresAtNs, other.expiresAtNs));
        }

        boolean covers(Hint other) {
            if (other.minY < this.minY || other.maxY > this.maxY) return false;
            if (other.starts != null && !other.starts.isEmpty()) {
                if (this.starts == null) return false;
                for (StructureStart s : other.starts) {
                    if (!this.starts.contains(s)) return false;
                }
            }
            return true;
        }
    }

    private final ExpiringLongMap<Hint> hints = new ExpiringLongMap<>(64, MAX_HINTS, 10_000_000_000L, Hint::expiresAtNs);
    private final LongCooldownMap portalScanDedup = new LongCooldownMap(128, MAX_PORTAL_DEDUP, PORTAL_SCAN_DEDUP_NS);

    public boolean isEmpty() { return hints.isEmpty(); }

    public Hint get(int cx, int cz) { return hints.get(ChunkKeys.pack(cx, cz), System.nanoTime()); }

    public boolean register(int tx, int tz, int minY, int maxY, List<StructureStart> starts, int hop, int dirX, int dirZ, long now) {
        Hint incoming = new Hint(minY, maxY, starts == null || starts.isEmpty() ? List.of() : List.copyOf(starts),
            hop, dirX, dirZ, now + HINT_TTL_NS);
        boolean[] expanded = {true};
        boolean upserted = hints.upsert(ChunkKeys.pack(tx, tz), incoming, now, (existing, inc) -> {
            expanded[0] = !existing.covers(inc);
            return existing.merge(inc);
        });
        return upserted && expanded[0];
    }

    private synchronized boolean tryClaimPortalFaceScan(int bx, int bz, int dirIdx, long now) {
        long key = ChunkKeys.pack(bx, bz) ^ ((long) dirIdx * 0x9E3779B97F4A7C15L);
        return portalScanDedup.tryAcquire(key, now, PORTAL_SCAN_DEDUP_NS);
    }

    public void scanAroundPlayer(
        ServerLevel level, boolean supportsUndergroundHints,
        int playerBlockX, int playerBlockY, int playerBlockZ,
        int vanillaRadius, int horizonRadius, LongConsumer onUpgradedPos
    ) {
        if (!supportsUndergroundHints || horizonRadius <= vanillaRadius) return;
        int cx = playerBlockX >> 4;
        int cz = playerBlockZ >> 4;
        LevelChunk self = NmsBridge.INSTANCE.getFullChunkIfLoaded(level, cx, cz);
        if (self == null) return;

        int selfSurfaceY = self.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, playerBlockX & 15, playerBlockZ & 15);
        if (playerBlockY >= selfSurfaceY - UNDERGROUND_DEPTH_MARGIN) return;

        long now = System.nanoTime();
        int minY = level.getMinY();
        int minSectionY = level.getMinSectionY();
        int scanR = Math.min(vanillaRadius, 10);

        // L1A: Underground structure continuity from loaded chunks (direct starts + references)
        List<StructureStart> seenStarts = null;
        int structScanRad = Math.min(scanR, 6);
        for (int dx = -structScanRad; dx <= structScanRad; dx++) {
            for (int dz = -structScanRad; dz <= structScanRad; dz++) {
                LevelChunk lc = NmsBridge.INSTANCE.getFullChunkIfLoaded(level, cx + dx, cz + dz);
                if (lc == null) continue;
                var starts = lc.getAllStarts();
                if (!starts.isEmpty()) {
                    for (StructureStart start : starts.values()) {
                        seenStarts = registerUndergroundStart(start, seenStarts, cx, cz, vanillaRadius, horizonRadius, minY, selfSurfaceY, now, onUpgradedPos);
                    }
                }
                var refs = lc.getAllReferences();
                if (!refs.isEmpty()) {
                    for (var entry : refs.entrySet()) {
                        Structure structure = entry.getKey();
                        var refPositions = entry.getValue();
                        if (refPositions == null || refPositions.isEmpty()) continue;
                        var it = refPositions.iterator();
                        while (it.hasNext()) {
                            long refPos = it.nextLong();
                            int rx = ChunkPos.getX(refPos);
                            int rz = ChunkPos.getZ(refPos);
                            if (Math.abs(rx - cx) <= structScanRad && Math.abs(rz - cz) <= structScanRad) continue;
                            LevelChunk refChunk = NmsBridge.INSTANCE.getFullChunkIfLoaded(level, rx, rz);
                            if (refChunk == null) continue;
                            StructureStart start = refChunk.getStartForStructure(structure);
                            seenStarts = registerUndergroundStart(start, seenStarts, cx, cz, vanillaRadius, horizonRadius, minY, selfSurfaceY, now, onUpgradedPos);
                        }
                    }
                }
            }
        }

        // L1B: Vanilla border face portal scan
        int bandMinSec = Math.max(minSectionY, (playerBlockY - 32) >> 4);
        int bandMaxSec = Math.min(minSectionY + level.getSectionsCount() - 1, (Math.min(selfSurfaceY - 12, playerBlockY + 48)) >> 4);
        if (bandMinSec > bandMaxSec) return;

        for (int d = -scanR; d <= scanR; d++) {
            inspectBorderPortal(level, cx + d, cz - scanR, 0, -1, 0, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            inspectBorderPortal(level, cx + d, cz + scanR, 0, 1, 1, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            if (d > -scanR && d < scanR) {
                inspectBorderPortal(level, cx - scanR, cz + d, -1, 0, 2, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
                inspectBorderPortal(level, cx + scanR, cz + d, 1, 0, 3, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            }
        }
    }

    public void propagateFromSynthetic(
        int cx, int cz, Hint hint, LevelChunkSection[] sections, LevelChunkSection solidStoneSection,
        int minY, int minSectionY, int ugMinSec, int ugMaxSecExclusive, LongConsumer onUpgradedPos
    ) {
        if (hint == null || hint.hop() >= MAX_WAVEFRONT_HOPS) return;
        int dirX = hint.dirX(), dirZ = hint.dirZ();
        if (dirX == 0 && dirZ == 0) return;

        int airCount = 0;
        int pMinY = Integer.MAX_VALUE, pMaxY = Integer.MIN_VALUE;
        int pMinH = 16, pMaxH = -1;
        boolean scanX = dirZ != 0;
        int fixed = (dirZ > 0 || dirX > 0) ? 15 : 0;

        for (int si = Math.max(0, ugMinSec), end = Math.min(sections.length, ugMaxSecExclusive); si < end; si++) {
            LevelChunkSection sec = sections[si];
            if (sec == solidStoneSection) continue;
            int secBaseY = (minSectionY + si) << 4;
            if (sec == null || sec.hasOnlyAir()) {
                airCount += 256;
                if (secBaseY < pMinY) pMinY = secBaseY;
                if (secBaseY + 15 > pMaxY) pMaxY = secBaseY + 15;
                pMinH = 0;
                pMaxH = 15;
                continue;
            }
            if (!sec.getStates().maybeHas(IS_AIR)) continue;
            for (int ly = 0; ly < 16; ly++) {
                int wy = secBaseY + ly;
                for (int u = 0; u < 16; u++) {
                    BlockState st = scanX ? sec.getBlockState(u, ly, fixed) : sec.getBlockState(fixed, ly, u);
                    if (st.isAir()) {
                        airCount++;
                        if (wy < pMinY) pMinY = wy;
                        if (wy > pMaxY) pMaxY = wy;
                        if (u < pMinH) pMinH = u;
                        if (u > pMaxH) pMaxH = u;
                    }
                }
            }
        }
        if (airCount < PORTAL_AIR_MIN_CELLS
            || (pMaxY - pMinY + 1) < PORTAL_MIN_SPAN_V
            || (pMaxH - pMinH + 1) < PORTAL_MIN_SPAN_H) {
            return;
        }

        int nextX = cx + dirX, nextZ = cz + dirZ;
        int propMinY = Math.max(minY, pMinY - 16);
        int propMaxY = pMaxY + 16;
        if (register(nextX, nextZ, propMinY, propMaxY, null, hint.hop() + 1, dirX, dirZ, System.nanoTime()) && onUpgradedPos != null) {
            onUpgradedPos.accept(ChunkKeys.pack(nextX, nextZ));
        }
    }

    private List<StructureStart> registerUndergroundStart(
        StructureStart start, List<StructureStart> seenStarts,
        int cx, int cz, int vanillaRadius, int horizonRadius,
        int minY, int selfSurfaceY, long now, LongConsumer onUpgradedPos
    ) {
        if (start == null || !start.isValid()) return seenStarts;
        BoundingBox bb = start.getBoundingBox();
        if (bb.maxY() >= selfSurfaceY - 4) return seenStarts;
        if (seenStarts != null && seenStarts.contains(start)) return seenStarts;
        if (seenStarts == null) seenStarts = new ArrayList<>(4);
        seenStarts.add(start);

        int pad = Beardifier.BEARD_KERNEL_RADIUS;
        int minCx = (bb.minX() - pad) >> 4, maxCx = (bb.maxX() + pad) >> 4;
        int minCz = (bb.minZ() - pad) >> 4, maxCz = (bb.maxZ() + pad) >> 4;
        int hMinY = Math.max(minY, bb.minY() - 8);
        int hMaxY = Math.min(selfSurfaceY - 12, bb.maxY() + 8);
        if (hMaxY <= hMinY) return seenStarts;
        List<StructureStart> single = List.of(start);
        for (int tx = minCx; tx <= maxCx; tx++) {
            for (int tz = minCz; tz <= maxCz; tz++) {
                int dist = Math.max(Math.abs(tx - cx), Math.abs(tz - cz));
                if (dist > vanillaRadius && dist <= horizonRadius) {
                    if (register(tx, tz, hMinY, hMaxY, single, 0, 0, 0, now) && onUpgradedPos != null) {
                        onUpgradedPos.accept(ChunkKeys.pack(tx, tz));
                    }
                }
            }
        }
        return seenStarts;
    }

    private void inspectBorderPortal(
        ServerLevel level, int bx, int bz, int dirX, int dirZ, int dirIdx,
        int cx, int cz, int vanillaRadius, int horizonRadius,
        int minY, int minSectionY, int bandMinSec, int bandMaxSec,
        long now, LongConsumer onUpgradedPos
    ) {
        int tx = bx + dirX, tz = bz + dirZ;
        if (Math.max(Math.abs(tx - cx), Math.abs(tz - cz)) > horizonRadius) return;
        if (!tryClaimPortalFaceScan(bx, bz, dirIdx, now)) return;
        LevelChunk border = NmsBridge.INSTANCE.getFullChunkIfLoaded(level, bx, bz);
        if (border == null) return;
        LevelChunkSection[] secs = border.getSections();
        boolean scanX = dirZ != 0;
        int fixed = (dirZ > 0 || dirX > 0) ? 15 : 0;

        int airCount = 0;
        int pMinY = Integer.MAX_VALUE, pMaxY = Integer.MIN_VALUE;
        int pMinH = 16, pMaxH = -1;
        for (int secY = bandMinSec; secY <= bandMaxSec; secY++) {
            int si = secY - minSectionY;
            if (si < 0 || si >= secs.length) continue;
            LevelChunkSection sec = secs[si];
            int secBaseY = secY << 4;
            if (sec == null || sec.hasOnlyAir()) {
                airCount += 256;
                if (secBaseY < pMinY) pMinY = secBaseY;
                if (secBaseY + 15 > pMaxY) pMaxY = secBaseY + 15;
                pMinH = 0;
                pMaxH = 15;
                continue;
            }
            if (!sec.getStates().maybeHas(IS_AIR)) continue;
            for (int ly = 0; ly < 16; ly++) {
                int wy = secBaseY + ly;
                for (int u = 0; u < 16; u++) {
                    BlockState st = scanX ? sec.getBlockState(u, ly, fixed) : sec.getBlockState(fixed, ly, u);
                    if (st.isAir()) {
                        airCount++;
                        if (wy < pMinY) pMinY = wy;
                        if (wy > pMaxY) pMaxY = wy;
                        if (u < pMinH) pMinH = u;
                        if (u > pMaxH) pMaxH = u;
                    }
                }
            }
        }
        if (airCount < PORTAL_AIR_MIN_CELLS
            || (pMaxY - pMinY + 1) < PORTAL_MIN_SPAN_V
            || (pMaxH - pMinH + 1) < PORTAL_MIN_SPAN_H) {
            return;
        }
        int hMinY = Math.max(minY, pMinY - 16);
        int hMaxY = pMaxY + 16;
        if (register(tx, tz, hMinY, hMaxY, null, 1, dirX, dirZ, now) && onUpgradedPos != null) {
            onUpgradedPos.accept(ChunkKeys.pack(tx, tz));
        }
    }
}
