package dev.skyhorizons.chunk.synth;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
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
 * Demand-driven underground visibility & wavefront portal index for any open-surface dimension
 * ({@link WorldModel#supportsUndergroundHints()}).
 *
 * <ul>
 *   <li><b>L0 (Exact-Column Depth Gate)</b>: Activates only when {@code playerBlockY < surfaceY(px, pz) - 24}.</li>
 *   <li><b>L1A (Structure Continuity)</b>: Follows both {@code getAllStarts()} and {@code getAllReferences()}
 *       so edge-overlapping mega-structures (Ancient City, Mineshaft, custom dungeons) extend seamlessly.</li>
 *   <li><b>L1B (VD-Boundary Portal Culling + Wavefront Propagation)</b>: Detects open cavern mouths
 *       (&ge; 24 air blocks and &ge; 4x4 span) on VD perimeter faces and dynamically propagates the
 *       wavefront up to {@code MAX_WAVEFRONT_HOPS} chunks as synthesized underground chunks reveal
 *       continuing caverns—stopping immediately when a cave closes off.</li>
 * </ul>
 */
final class UndergroundPortalIndex {
    static final long HINT_TTL_NS = 30_000_000_000L;
    private static final long PORTAL_SCAN_COOLDOWN_NS = 2_500_000_000L;
    private static final int MAX_HINTS = 1024;
    private static final int MAX_PORTAL_COOLDOWNS = 2048;
    private static final int PORTAL_MIN_AIR = 24;
    private static final int PORTAL_MIN_SPAN = 4;
    private static final int INITIAL_PORTAL_PROPAGATE = 2;
    private static final int MAX_WAVEFRONT_HOPS = 6;
    private static final Predicate<BlockState> IS_AIR = BlockState::isAir;

    public record Hint(int minY, int maxY, List<StructureStart> starts, int hop, int dirX, int dirZ, long expiresAtNs) {
        Hint merge(int otherMinY, int otherMaxY, List<StructureStart> otherStarts, int otherHop, int otherDirX, int otherDirZ, long newExpiry) {
            int mergedMin = Math.min(this.minY, otherMinY);
            int mergedMax = Math.max(this.maxY, otherMaxY);
            List<StructureStart> mergedStarts = this.starts;
            if (!otherStarts.isEmpty()) {
                if (this.starts.isEmpty()) {
                    mergedStarts = otherStarts;
                } else {
                    List<StructureStart> combined = new ArrayList<>(this.starts.size() + otherStarts.size());
                    combined.addAll(this.starts);
                    for (StructureStart s : otherStarts) {
                        if (!combined.contains(s)) combined.add(s);
                    }
                    mergedStarts = List.copyOf(combined);
                }
            }
            int bestHop = Math.min(this.hop, otherHop);
            int dx = this.dirX != 0 || this.dirZ != 0 ? this.dirX : otherDirX;
            int dz = this.dirX != 0 || this.dirZ != 0 ? this.dirZ : otherDirZ;
            return new Hint(mergedMin, mergedMax, mergedStarts, bestHop, dx, dz, Math.max(this.expiresAtNs, newExpiry));
        }

        boolean covers(int otherMinY, int otherMaxY, List<StructureStart> otherStarts) {
            if (otherMinY < this.minY || otherMaxY > this.maxY) return false;
            for (StructureStart s : otherStarts) {
                if (!this.starts.contains(s)) return false;
            }
            return true;
        }
    }

    private final Long2ObjectOpenHashMap<Hint> hints = new Long2ObjectOpenHashMap<>(64);
    private final Long2LongOpenHashMap portalFaceCooldown = new Long2LongOpenHashMap(256);
    {
        portalFaceCooldown.defaultReturnValue(Long.MIN_VALUE);
    }
    private volatile boolean empty = true;

    public boolean isEmpty() {
        return empty;
    }

    public Hint get(int cx, int cz) {
        return get(cx, cz, System.nanoTime());
    }

    Hint get(int cx, int cz, long now) {
        if (empty) return null;
        long key = ((long) cz << 32) | (cx & 0xFFFFFFFFL);
        synchronized (hints) {
            Hint h = hints.get(key);
            if (h == null) return null;
            if (now - h.expiresAtNs() > 0L) {
                hints.remove(key);
                empty = hints.isEmpty();
                return null;
            }
            return h;
        }
    }

    public boolean register(int tx, int tz, int minY, int maxY, List<StructureStart> starts, long now) {
        return register(tx, tz, minY, maxY, starts, 0, 0, 0, now);
    }

    public boolean register(int tx, int tz, int minY, int maxY, List<StructureStart> starts, int hop, int dirX, int dirZ, long now) {
        long key = ((long) tz << 32) | (tx & 0xFFFFFFFFL);
        long expiry = now + HINT_TTL_NS;
        synchronized (hints) {
            if (hints.size() >= MAX_HINTS) {
                pruneExpiredLocked(now);
                if (hints.size() >= MAX_HINTS) return false;
            }
            Hint existing = hints.get(key);
            if (existing != null && now - existing.expiresAtNs() <= 0L) {
                boolean expanded = !existing.covers(minY, maxY, starts);
                hints.put(key, existing.merge(minY, maxY, starts, hop, dirX, dirZ, expiry));
                return expanded;
            }
            hints.put(key, new Hint(minY, maxY, starts.isEmpty() ? List.of() : List.copyOf(starts), hop, dirX, dirZ, expiry));
            empty = false;
            return true;
        }
    }

    private void pruneExpiredLocked(long now) {
        var it = hints.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().expiresAtNs() > 0L) {
                it.remove();
            }
        }
        empty = hints.isEmpty();
    }

    private boolean tryClaimPortalFaceScan(int bx, int bz, int dirIdx, long now) {
        long key = (((long) (bx & 0x3FFFFFFF)) << 32) | ((long) (bz & 0x3FFFFFFF) << 2) | (dirIdx & 3L);
        synchronized (portalFaceCooldown) {
            long prev = portalFaceCooldown.get(key);
            if (prev != Long.MIN_VALUE && now - prev < PORTAL_SCAN_COOLDOWN_NS) {
                return false;
            }
            if (portalFaceCooldown.size() >= MAX_PORTAL_COOLDOWNS) {
                portalFaceCooldown.long2LongEntrySet().removeIf(e -> now - e.getLongValue() >= PORTAL_SCAN_COOLDOWN_NS);
                if (portalFaceCooldown.size() >= MAX_PORTAL_COOLDOWNS) {
                    portalFaceCooldown.clear();
                }
            }
            portalFaceCooldown.put(key, now);
            return true;
        }
    }

    /**
     * Executes L0 exact-column depth gate + L1A structure continuity + L1B VD-boundary portal culling
     * for any dimension where {@code supportsUndergroundHints} is true.
     */
    public void scanAroundPlayer(
        ServerLevel level,
        boolean supportsUndergroundHints,
        int playerBlockX, int playerBlockY, int playerBlockZ,
        int vanillaRadius, int horizonRadius,
        LongConsumer onUpgradedPos
    ) {
        if (!supportsUndergroundHints || horizonRadius <= vanillaRadius) return;

        int cx = playerBlockX >> 4;
        int cz = playerBlockZ >> 4;

        LevelChunk selfChunk = level.moonrise$getFullChunkIfLoaded(cx, cz);
        if (selfChunk == null) return;
        int selfSurfaceY = selfChunk.getHeight(Heightmap.Types.WORLD_SURFACE, playerBlockX & 15, playerBlockZ & 15);
        if (playerBlockY >= selfSurfaceY - 24) return;

        long now = System.nanoTime();
        int minY = level.getMinY();
        int minSectionY = level.getMinSectionY();
        int scanR = Math.max(2, Math.min(vanillaRadius, 10));

        // L1A: Underground Structure Continuity (direct anchors + off-center reference resolution).
        int structR = Math.min(scanR, 6);
        List<StructureStart> seenStarts = null;
        for (int dz = -structR; dz <= structR; dz++) {
            for (int dx = -structR; dx <= structR; dx++) {
                LevelChunk chunk = level.moonrise$getFullChunkIfLoaded(cx + dx, cz + dz);
                if (chunk == null) continue;
                var startsMap = chunk.getAllStarts();
                if (!startsMap.isEmpty()) {
                    for (StructureStart start : startsMap.values()) {
                        seenStarts = registerUndergroundStart(
                            start, seenStarts, cx, cz, vanillaRadius, horizonRadius, minY, selfSurfaceY, now, onUpgradedPos);
                    }
                }
                var refsMap = chunk.getAllReferences();
                if (!refsMap.isEmpty()) {
                    for (var entry : refsMap.entrySet()) {
                        Structure structure = entry.getKey();
                        var refPositions = entry.getValue();
                        if (refPositions == null || refPositions.isEmpty()) continue;
                        var it = refPositions.iterator();
                        while (it.hasNext()) {
                            long refPos = it.nextLong();
                            int rx = ChunkPos.getX(refPos);
                            int rz = ChunkPos.getZ(refPos);
                            if (Math.abs(rx - cx) <= structR && Math.abs(rz - cz) <= structR) continue;
                            LevelChunk refChunk = level.moonrise$getFullChunkIfLoaded(rx, rz);
                            if (refChunk == null) continue;
                            StructureStart start = refChunk.getStartForStructure(structure);
                            seenStarts = registerUndergroundStart(
                                start, seenStarts, cx, cz, vanillaRadius, horizonRadius, minY, selfSurfaceY, now, onUpgradedPos);
                        }
                    }
                }
            }
        }

        // L1B: VD-Boundary Portal Culling (detect large open cavern mouths on VD perimeter faces).
        int bandMinSec = Math.max(minSectionY, (Math.max(minY, playerBlockY - 32)) >> 4);
        int bandMaxSec = Math.min(minSectionY + level.getSectionsCount() - 1, (Math.min(selfSurfaceY - 16, playerBlockY + 32)) >> 4);
        if (bandMaxSec < bandMinSec) return;

        for (int i = -scanR; i <= scanR; i++) {
            inspectBorderPortal(level, cx + i, cz - scanR, 0, -1, 0, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            inspectBorderPortal(level, cx + i, cz + scanR, 0, 1, 1, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            if (i > -scanR && i < scanR) {
                inspectBorderPortal(level, cx - scanR, cz + i, -1, 0, 2, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
                inspectBorderPortal(level, cx + scanR, cz + i, 1, 0, 3, cx, cz, vanillaRadius, horizonRadius, minY, minSectionY, bandMinSec, bandMaxSec, now, onUpgradedPos);
            }
        }
    }

    /**
     * Wavefront Portal Propagation: after synthesizing an underground band for {@code (cx, cz)},
     * inspects its outward face along {@code (hint.dirX, hint.dirZ)}. If a large cavern mouth
     * continues past the chunk boundary and {@code hop < MAX_WAVEFRONT_HOPS}, propagates the
     * hint one step further outward; stops immediately when the cave closes into solid rock.
     */
    public void propagateFromSynthetic(
        int cx, int cz,
        Hint hint,
        LevelChunkSection[] sections,
        LevelChunkSection solidStoneSection,
        int minY, int minSectionY,
        int ugMinSec, int ugMaxSecExclusive,
        LongConsumer onUpgradedPos
    ) {
        if (hint == null || hint.hop() >= MAX_WAVEFRONT_HOPS) return;
        int dirX = hint.dirX();
        int dirZ = hint.dirZ();
        if (dirX == 0 && dirZ == 0) return;

        int airCount = 0;
        int pMinY = Integer.MAX_VALUE;
        int pMaxY = Integer.MIN_VALUE;
        int pMinH = 16;
        int pMaxH = -1;
        boolean scanX = dirZ != 0;
        int fixedCoord = (dirX > 0 || dirZ > 0) ? 15 : 0;

        for (int idx = Math.max(0, ugMinSec); idx < Math.min(sections.length, ugMaxSecExclusive); idx++) {
            LevelChunkSection sec = sections[idx];
            if (sec == solidStoneSection) continue;
            int secBaseY = (minSectionY + idx) << 4;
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
                for (int h = 0; h < 16; h++) {
                    BlockState st = scanX ? sec.getBlockState(h, ly, fixedCoord) : sec.getBlockState(fixedCoord, ly, h);
                    if (st.isAir()) {
                        airCount++;
                        if (wy < pMinY) pMinY = wy;
                        if (wy > pMaxY) pMaxY = wy;
                        if (h < pMinH) pMinH = h;
                        if (h > pMaxH) pMaxH = h;
                    }
                }
            }
        }

        if (airCount < PORTAL_MIN_AIR || (pMaxY - pMinY + 1) < PORTAL_MIN_SPAN || (pMaxH - pMinH + 1) < PORTAL_MIN_SPAN) {
            return; // Cave closed off -> stop wavefront immediately!
        }

        int tx = cx + dirX;
        int tz = cz + dirZ;
        int hMinY = Math.max(minY, pMinY - 16);
        int hMaxY = pMaxY + 16;
        if (register(tx, tz, hMinY, hMaxY, List.of(), hint.hop() + 1, dirX, dirZ, System.nanoTime())) {
            if (onUpgradedPos != null) {
                onUpgradedPos.accept(((long) tz << 32) | (tx & 0xFFFFFFFFL));
            }
        }
    }

    private List<StructureStart> registerUndergroundStart(
        StructureStart start,
        List<StructureStart> seenStarts,
        int cx, int cz, int vanillaRadius, int horizonRadius,
        int minY, int selfSurfaceY, long now, LongConsumer onUpgradedPos
    ) {
        if (start == null || !start.isValid()) return seenStarts;
        BoundingBox bb = start.getBoundingBox();
        if (bb.maxY() >= selfSurfaceY - 8) return seenStarts;
        if (seenStarts != null && seenStarts.contains(start)) return seenStarts;
        if (seenStarts == null) seenStarts = new ArrayList<>(4);
        seenStarts.add(start);

        int pad = Beardifier.BEARD_KERNEL_RADIUS;
        int cMinX = (bb.minX() - pad) >> 4;
        int cMaxX = (bb.maxX() + pad) >> 4;
        int cMinZ = (bb.minZ() - pad) >> 4;
        int cMaxZ = (bb.maxZ() + pad) >> 4;
        int hMinY = Math.max(minY, bb.minY() - 8);
        int hMaxY = Math.min(selfSurfaceY - 12, bb.maxY() + 8);
        if (hMaxY <= hMinY) return seenStarts;
        List<StructureStart> singleList = List.of(start);
        for (int tz = cMinZ; tz <= cMaxZ; tz++) {
            for (int tx = cMinX; tx <= cMaxX; tx++) {
                int dist = Math.max(Math.abs(tx - cx), Math.abs(tz - cz));
                if (dist <= vanillaRadius || dist > horizonRadius) continue;
                if (register(tx, tz, hMinY, hMaxY, singleList, 0, 0, 0, now)) {
                    onUpgradedPos.accept(((long) tz << 32) | (tx & 0xFFFFFFFFL));
                }
            }
        }
        return seenStarts;
    }

    private void inspectBorderPortal(
        ServerLevel level,
        int bx, int bz, int dirX, int dirZ, int dirIdx,
        int cx, int cz, int vanillaRadius, int horizonRadius,
        int minY, int minSectionY, int bandMinSec, int bandMaxSec,
        long now, LongConsumer onUpgradedPos
    ) {
        if (!tryClaimPortalFaceScan(bx, bz, dirIdx, now)) return;
        LevelChunk chunk = level.moonrise$getFullChunkIfLoaded(bx, bz);
        if (chunk == null) return;
        LevelChunkSection[] sections = chunk.getSections();
        int airCount = 0;
        int pMinY = Integer.MAX_VALUE;
        int pMaxY = Integer.MIN_VALUE;
        int pMinH = 16;
        int pMaxH = -1;
        boolean scanX = dirZ != 0;
        int fixedCoord = (dirX > 0 || dirZ > 0) ? 15 : 0;

        for (int secY = bandMinSec; secY <= bandMaxSec; secY++) {
            int idx = secY - minSectionY;
            if (idx < 0 || idx >= sections.length) continue;
            LevelChunkSection sec = sections[idx];
            if (sec == null) continue;
            if (!sec.hasOnlyAir() && !sec.getStates().maybeHas(IS_AIR)) continue;
            int secBaseY = secY << 4;
            if (sec.hasOnlyAir()) {
                airCount += 256;
                if (secBaseY < pMinY) pMinY = secBaseY;
                if (secBaseY + 15 > pMaxY) pMaxY = secBaseY + 15;
                pMinH = 0;
                pMaxH = 15;
                continue;
            }
            for (int ly = 0; ly < 16; ly++) {
                int wy = secBaseY + ly;
                for (int h = 0; h < 16; h++) {
                    BlockState st = scanX ? sec.getBlockState(h, ly, fixedCoord) : sec.getBlockState(fixedCoord, ly, h);
                    if (st.isAir()) {
                        airCount++;
                        if (wy < pMinY) pMinY = wy;
                        if (wy > pMaxY) pMaxY = wy;
                        if (h < pMinH) pMinH = h;
                        if (h > pMaxH) pMaxH = h;
                    }
                }
            }
        }

        if (airCount < PORTAL_MIN_AIR || (pMaxY - pMinY + 1) < PORTAL_MIN_SPAN || (pMaxH - pMinH + 1) < PORTAL_MIN_SPAN) {
            return;
        }
        int hMinY = Math.max(minY, pMinY - 16);
        int hMaxY = pMaxY + 16;
        for (int step = 1; step <= INITIAL_PORTAL_PROPAGATE; step++) {
            int tx = bx + dirX * step;
            int tz = bz + dirZ * step;
            int dist = Math.max(Math.abs(tx - cx), Math.abs(tz - cz));
            if (dist <= vanillaRadius || dist > horizonRadius) continue;
            if (register(tx, tz, hMinY, hMaxY, List.of(), step, dirX, dirZ, now)) {
                onUpgradedPos.accept(((long) tz << 32) | (tx & 0xFFFFFFFFL));
            }
        }
    }
}
