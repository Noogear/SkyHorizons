package dev.skyhorizons.synth;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ExpiringLongMap;
import dev.skyhorizons.nms.NmsWorldAccess;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/**
 * Underground visibility oracle & wavefront portal propagation index (L0 + L1A + L1B).
 * Backed by {@link ExpiringLongMap} and {@link NmsWorldAccess}.
 */
public final class UndergroundWavefront {
    private static final long HINT_TTL_NS = 120_000_000_000L;
    private static final int MAX_HINTS = 1024;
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
            int bestDx = this.hop <= other.hop ? this.dirX : other.dirX;
            int bestDz = this.hop <= other.hop ? this.dirZ : other.dirZ;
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
    private final Long2LongOpenHashMap portalScanDedup = new Long2LongOpenHashMap(128);
    private long lastDedupPruneNs;

    public boolean isEmpty() { return hints.isEmpty(); }

    public Hint get(int cx, int cz) { return hints.get(ChunkKeys.pack(cx, cz), System.nanoTime()); }

    public boolean register(int tx, int tz, int minY, int maxY, List<StructureStart> starts, int hop, int dirX, int dirZ, long now) {
        Hint incoming = new Hint(minY, maxY, starts == null || starts.isEmpty() ? List.of() : List.copyOf(starts),
            hop, dirX, dirZ, now + HINT_TTL_NS);
        return hints.upsert(ChunkKeys.pack(tx, tz), incoming, now, (existing, inc) -> {
            if (existing.covers(inc)) return existing;
            return existing.merge(inc);
        });
    }

    private synchronized boolean tryClaimPortalFaceScan(int bx, int bz, int dirIdx, long now) {
        if (now - lastDedupPruneNs >= PORTAL_SCAN_DEDUP_NS) {
            var it = portalScanDedup.long2LongEntrySet().fastIterator();
            while (it.hasNext()) {
                if (now >= it.next().getLongValue()) it.remove();
            }
            lastDedupPruneNs = now;
        }
        long key = (ChunkKeys.pack(bx, bz) ^ ((long) dirIdx * 0x9E3779B97F4A7C15L));
        long exp = portalScanDedup.get(key);
        if (exp != 0L && now < exp) return false;
        portalScanDedup.put(key, now + PORTAL_SCAN_DEDUP_NS);
        return true;
    }

    public void scanAroundPlayer(
        ServerLevel level, boolean supportsUndergroundHints,
        int playerBlockX, int playerBlockY, int playerBlockZ,
        int vanillaRadius, int horizonRadius, LongConsumer onUpgradedPos
    ) {
        if (!supportsUndergroundHints || horizonRadius <= vanillaRadius) return;
        int cx = playerBlockX >> 4;
        int cz = playerBlockZ >> 4;
        LevelChunk self = NmsWorldAccess.getFullChunkIfLoaded(level, cx, cz);
        if (self == null) return;

        int selfSurfaceY = self.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, playerBlockX & 15, playerBlockZ & 15);
        if (playerBlockY >= selfSurfaceY - UNDERGROUND_DEPTH_MARGIN) return;

        long now = System.nanoTime();
        int minY = level.getMinY();
        int minSectionY = level.getMinSectionY();

        // L1A: Underground structure continuity from loaded chunks
        List<StructureStart> seenStarts = null;
        int structScanRad = Math.min(vanillaRadius, 6);
        for (int dx = -structScanRad; dx <= structScanRad; dx++) {
            for (int dz = -structScanRad; dz <= structScanRad; dz++) {
                LevelChunk lc = NmsWorldAccess.getFullChunkIfLoaded(level, cx + dx, cz + dz);
                if (lc == null) continue;
                var starts = lc.getAllStarts();
                if (!starts.isEmpty()) {
                    for (StructureStart start : starts.values()) {
                        seenStarts = registerUndergroundStart(start, seenStarts, cx, cz, vanillaRadius, horizonRadius, minY, selfSurfaceY, now, onUpgradedPos);
                    }
                }
            }
        }

        // L1B: Vanilla border face portal scan
        int r = vanillaRadius;
        int bandMinSec = Math.max(minSectionY, (playerBlockY - 32) >> 4);
        int bandMaxSec = Math.min(minSectionY + level.getSectionsCount() - 1, (Math.min(selfSurfaceY - 12, playerBlockY + 48)) >> 4);
        if (bandMinSec > bandMaxSec) return;

        for (int d = -r; d <= r; d++) {
            inspectBorderPortal(level, cx + d, cz - r, 0, -1, 0, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            inspectBorderPortal(level, cx + d, cz + r, 0, 1, 1, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            inspectBorderPortal(level, cx - r, cz + d, -1, 0, 2, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            inspectBorderPortal(level, cx + r, cz + d, 1, 0, 3, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
        }
    }

    public void propagateFromSynthetic(
        int cx, int cz, Hint hint, LevelChunkSection[] sections, LevelChunkSection solidStoneSection,
        int minY, int minSectionY, int ugMinSec, int ugMaxSecExclusive, LongConsumer onUpgradedPos
    ) {
        if (hint == null || hint.hop() >= MAX_WAVEFRONT_HOPS) return;
        int dirX = hint.dirX(), dirZ = hint.dirZ();
        if (dirX == 0 && dirZ == 0) return;

        boolean scanX = dirZ != 0;
        int fixed = (dirZ > 0 || dirX > 0) ? 15 : 0;
        int openMinSec = Integer.MAX_VALUE, openMaxSec = Integer.MIN_VALUE;

        for (int si = ugMinSec; si < ugMaxSecExclusive; si++) {
            LevelChunkSection sec = sections[si];
            if (sec == null || sec == solidStoneSection || !sec.maybeHas(IS_AIR)) continue;
            int airCount = 0;
            int minU = 16, maxU = -1, minYLocal = 16, maxYLocal = -1;
            for (int ly = 0; ly < 16; ly++) {
                for (int u = 0; u < 16; u++) {
                    BlockState st = scanX ? sec.getBlockState(u, ly, fixed) : sec.getBlockState(fixed, ly, u);
                    if (st.isAir()) {
                        airCount++;
                        if (u < minU) minU = u;
                        if (u > maxU) maxU = u;
                        if (ly < minYLocal) minYLocal = ly;
                        if (ly > maxYLocal) maxYLocal = ly;
                    }
                }
            }
            if (airCount >= PORTAL_AIR_MIN_CELLS
                && (maxU - minU + 1) >= PORTAL_MIN_SPAN_H
                && (maxYLocal - minYLocal + 1) >= PORTAL_MIN_SPAN_V) {
                if (si < openMinSec) openMinSec = si;
                if (si > openMaxSec) openMaxSec = si;
            }
        }
        if (openMinSec > openMaxSec) return;

        int nextX = cx + dirX, nextZ = cz + dirZ;
        int propMinY = Math.max(minY, (minSectionY + openMinSec) << 4);
        int propMaxY = (minSectionY + openMaxSec + 1) << 4;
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

        int minCx = bb.minX() >> 4, maxCx = bb.maxX() >> 4;
        int minCz = bb.minZ() >> 4, maxCz = bb.maxZ() >> 4;
        int hMinY = Math.max(minY, bb.minY() - 8);
        int hMaxY = bb.maxY() + 8;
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
        LevelChunk border = NmsWorldAccess.getFullChunkIfLoaded(level, bx, bz);
        if (border == null) return;
        LevelChunkSection[] secs = border.getSections();
        boolean scanX = dirZ != 0;
        int fixed = (dirZ > 0 || dirX > 0) ? 15 : 0;

        int openMinSec = Integer.MAX_VALUE, openMaxSec = Integer.MIN_VALUE;
        for (int secY = bandMinSec; secY <= bandMaxSec; secY++) {
            int si = secY - minSectionY;
            if (si < 0 || si >= secs.length) continue;
            LevelChunkSection sec = secs[si];
            if (sec == null || !sec.maybeHas(IS_AIR)) continue;
            int airCount = 0;
            int minU = 16, maxU = -1, minLy = 16, maxLy = -1;
            for (int ly = 0; ly < 16; ly++) {
                for (int u = 0; u < 16; u++) {
                    BlockState st = scanX ? sec.getBlockState(u, ly, fixed) : sec.getBlockState(fixed, ly, u);
                    if (st.isAir()) {
                        airCount++;
                        if (u < minU) minU = u;
                        if (u > maxU) maxU = u;
                        if (ly < minLy) minLy = ly;
                        if (ly > maxLy) maxLy = ly;
                    }
                }
            }
            if (airCount >= PORTAL_AIR_MIN_CELLS
                && (maxU - minU + 1) >= PORTAL_MIN_SPAN_H
                && (maxLy - minLy + 1) >= PORTAL_MIN_SPAN_V) {
                if (secY < openMinSec) openMinSec = secY;
                if (secY > openMaxSec) openMaxSec = secY;
            }
        }
        if (openMinSec <= openMaxSec) {
            int pMinY = Math.max(minY, openMinSec << 4);
            int pMaxY = (openMaxSec + 1) << 4;
            if (register(tx, tz, pMinY, pMaxY, null, 1, dirX, dirZ, now) && onUpgradedPos != null) {
                onUpgradedPos.accept(ChunkKeys.pack(tx, tz));
            }
        }
    }
}
