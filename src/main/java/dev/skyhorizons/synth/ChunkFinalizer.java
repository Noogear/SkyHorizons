package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.codec.FlatSectionEncoder;
import dev.skyhorizons.codec.SectionCompactor;
import dev.skyhorizons.nms.IsolatedGenWorld;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Post-generation finalizer for fallback {@link Noise3DPipeline} chunks: heightmap extraction,
 * solid-floor sealing, cross-chunk spillover stitching, sky/block lighting, border publishing,
 * and in-place buried occlusion + palette compaction.
 */
final class ChunkFinalizer {
    private static final Predicate<BlockState> IS_AIR = BlockState::isAir;

    private final ServerLevel level;
    private final PalettedContainerFactory containerFactory;
    private final WorldTopology topology;
    private final SynthTemplates templates;
    private final SyntheticLighting lighting;
    private final ChunkBorderIndex borderIndex;
    private final LevelChunkSection solidStoneSection;
    private final byte[] solidStoneBytes;
    private final int minY, minSectionY, sectionCount, heightBits;

    ChunkFinalizer(ServerLevel level, WorldTopology topology, SynthTemplates templates,
                   SyntheticLighting lighting, ChunkBorderIndex borderIndex) {
        this.level = level;
        this.containerFactory = level.palettedContainerFactory();
        this.topology = topology;
        this.templates = templates;
        this.lighting = lighting;
        this.borderIndex = borderIndex;
        this.solidStoneSection = templates.solidStoneSection;
        this.solidStoneBytes = templates.solidStoneBytes;
        this.minY = topology.minY();
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.heightBits = Mth.ceillog2(topology.worldHeight() + 1);
    }

    ChunkFrameEncoder.Snapshot finalizeChunk(
        int cx, int cz, BandPlanner.Plan plan, ProtoChunk proto, LevelChunkSection[] protoSections,
        IsolatedGenWorld singleLevel, boolean primedHeightmaps, int uniqueCount, boolean publishFullSummary,
        SynthScratch sc
    ) {
        int bandMinY = plan.bandMinY(), bandStartSec = (bandMinY >> 4) - minSectionY;
        int bandEndSec = bandStartSec + protoSections.length;
        LevelChunkSection[] extraTop = singleLevel != null ? singleLevel.extraTopSections() : null;
        int extraTopStartSec = singleLevel != null ? singleLevel.extraTopStartSectionY() : 0;
        int highestExtra = singleLevel != null ? singleLevel.highestExtraIndex() : -1;
        boolean hasExtraTop = extraTop != null && highestExtra >= 0;

        boolean[] secHasAir = protoSections.length > sc.secHasAir.length ? new boolean[protoSections.length] : sc.secHasAir;
        int[] surface = sc.surface;
        int minSurfaceY = Integer.MAX_VALUE, maxSurfaceY = Integer.MIN_VALUE;
        boolean anyNonAir = false;

        int highestNonAirIdx = -1;
        if (!primedHeightmaps) {
            for (int si = 0; si < protoSections.length; si++) {
                LevelChunkSection sec = protoSections[si];
                boolean onlyAir = sec == null || sec.hasOnlyAir();
                if (!onlyAir) highestNonAirIdx = si;
                secHasAir[si] = onlyAir || sec.getStates().maybeHas(IS_AIR);
            }
            if (highestNonAirIdx < 0 && highestExtra < 0 && bandStartSec == 0) {
                if (publishFullSummary) borderIndex.publishVoid(cx, cz);
                return null;
            }
        }

        for (int z = 0; z < 16; z++) {
            int row = z << 4;
            for (int x = 0; x < 16; x++) {
                int foundY = hasExtraTop ? scanExtraTop(extraTop, extraTopStartSec, highestExtra, x, z) : Integer.MIN_VALUE;
                if (foundY != Integer.MIN_VALUE) {
                    anyNonAir = true;
                } else if (primedHeightmaps) {
                    int h = proto.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                    if (h >= bandMinY) { foundY = h + 1; anyNonAir = true; }
                } else {
                    for (int si = highestNonAirIdx; si >= 0; si--) {
                        LevelChunkSection sec = protoSections[si];
                        if (sec == null || sec.hasOnlyAir()) continue;
                        int secBaseY = bandMinY + (si << 4);
                        if (!secHasAir[si]) { foundY = secBaseY + 16; anyNonAir = true; break; }
                        for (int ly = 15; ly >= 0; ly--) {
                            if (!sec.getBlockState(x, ly, z).isAir()) { foundY = secBaseY + ly + 1; anyNonAir = true; break; }
                        }
                        if (foundY != Integer.MIN_VALUE) break;
                    }
                }
                int sy = foundY != Integer.MIN_VALUE ? foundY : bandMinY;
                surface[row | x] = sy;
                if (sy < minSurfaceY) minSurfaceY = sy;
                if (sy > maxSurfaceY) maxSurfaceY = sy;
            }
        }

        if (!anyNonAir && bandStartSec == 0) {
            if (publishFullSummary) borderIndex.publishVoid(cx, cz);
            return null;
        }

        int collapseBelowSec = resolveSolidFloorSeal(minSurfaceY, bandStartSec, bandEndSec, primedHeightmaps, protoSections, secHasAir);

        ChunkFrameEncoder.Snapshot snap = sc.borrowSnapshot(sectionCount);
        snap.fastSection = solidStoneSection;
        snap.fastSectionBytes = solidStoneBytes;
        int solidEnd = Math.min(collapseBelowSec, sectionCount);
        if (solidEnd > 0) Arrays.fill(snap.sections, 0, solidEnd, solidStoneSection);
        for (int i = Math.max(collapseBelowSec, bandStartSec), end = Math.min(bandEndSec, sectionCount); i < end; i++) {
            LevelChunkSection s = protoSections[i - bandStartSec];
            if (s != null && !s.hasOnlyAir()) snap.sections[i] = s;
        }
        if (hasExtraTop) {
            int baseIdx = extraTopStartSec - minSectionY;
            for (int ei = 0; ei <= highestExtra; ei++) {
                LevelChunkSection s = extraTop[ei];
                int dst = baseIdx + ei;
                if (s != null && !s.hasOnlyAir() && dst >= 0 && dst < sectionCount) snap.sections[dst] = s;
            }
        }

        int pubMinSurfaceY = sc.hasTerrainSurfaceBounds ? sc.terrainMinSurfaceY : minSurfaceY;
        int pubMaxSurfaceY = sc.hasTerrainSurfaceBounds ? sc.terrainMaxSurfaceY : maxSurfaceY;

        Holder<Biome> domBiome = uniqueCount > 0 ? sc.uniqueBiomes[0] : topology.fallbackBiome();
        maxSurfaceY = stitchSpillover(cx, cz, snap, domBiome, surface, maxSurfaceY);
        snap.heights.put(Heightmap.Types.WORLD_SURFACE, sc.packHeightmapPooled(surface, minY, level.getHeight(), heightBits));
        if (topology.hasSky()) lighting.fillSkyLight(snap, surface, minSurfaceY, maxSurfaceY, snap.sections, sc);
        lighting.fillBlockLight(cx, cz, snap, sc);

        if (publishFullSummary || hasAnyBlockLight(snap.block)) {
            borderIndex.publishChunk(
                cx, cz, snap.block, sectionCount, pubMinSurfaceY, pubMaxSurfaceY, collapseBelowSec,
                uniqueCount == 1 ? sc.uniqueBiomes[0] : null
            );
        }

        int[] occludeTopY = null;
        int maxOccludeY = Integer.MIN_VALUE;
        BlockState filler = null;
        if (topology.hasSky()) {
            occludeTopY = sc.occludeTopY;
            maxOccludeY = FlatSectionEncoder.computeOccludeEnvelope(surface, 2, occludeTopY);
            filler = topology.defaultBlock();
        }
        for (int i = 0; i < sectionCount; i++) {
            LevelChunkSection sec = snap.sections[i];
            if (sec == null || sec == solidStoneSection || sec.hasOnlyAir()) continue;
            SectionCompactor.compactSynthetic(sec, (minSectionY + i) << 4, occludeTopY, maxOccludeY, filler);
        }
        return snap;
    }

    private boolean hasAnyBlockLight(net.minecraft.world.level.chunk.DataLayer[] block) {
        for (int i = 0; i < sectionCount; i++) {
            if (block[i + 1] != null) return true;
        }
        return false;
    }

    private int resolveSolidFloorSeal(int minSurfaceY, int bandStartSec, int bandEndSec,
                                      boolean primedHeightmaps, LevelChunkSection[] protoSections, boolean[] secHasAir) {
        int collapseBelowSec = bandStartSec;
        if (topology.hasSky() && minSurfaceY > minY + 18) {
            int candidate = Math.min(bandEndSec - 1, ((minSurfaceY - 2) >> 4) - minSectionY);
            int verified = -1;
            for (int s = candidate; s >= bandStartSec; s--) {
                boolean solid;
                if (primedHeightmaps) {
                    LevelChunkSection psec = protoSections[s - bandStartSec];
                    solid = psec != null && !psec.hasOnlyAir() && !psec.getStates().maybeHas(IS_AIR);
                } else {
                    solid = !secHasAir[s - bandStartSec];
                }
                if (solid) { verified = s; break; }
            }
            if (verified >= bandStartSec) collapseBelowSec = verified;
            else if (!topology.hasSolidFloor()) collapseBelowSec = 0;
        }
        return collapseBelowSec;
    }

    private int stitchSpillover(int cx, int cz, ChunkFrameEncoder.Snapshot snap, Holder<Biome> domBiome,
                                int[] surface, int maxSurfaceY) {
        List<ChunkBorderIndex.SpillBlock> spills = borderIndex.takeSpillover(cx, cz);
        if (spills == null) return maxSurfaceY;
        for (int i = 0, n = spills.size(); i < n; i++) {
            ChunkBorderIndex.SpillBlock sb = spills.get(i);
            int si = (sb.y() >> 4) - minSectionY;
            if (si < 0 || si >= sectionCount) continue;
            LevelChunkSection sec = snap.sections[si];
            if (sec == solidStoneSection) continue;
            if (sec == null) {
                sec = new LevelChunkSection(containerFactory.createForBlockStates(), templates.singleBiomeContainerFor(domBiome));
                snap.sections[si] = sec;
            }
            int ly = sb.y() & 15;
            if (sec.getBlockState(sb.x(), ly, sb.z()).isAir()) {
                sec.setBlockState(sb.x(), ly, sb.z(), sb.state(), false);
                int col = (sb.z() << 4) | sb.x(), ny = sb.y() + 1;
                if (ny > surface[col]) { surface[col] = ny; if (ny > maxSurfaceY) maxSurfaceY = ny; }
            }
        }
        return maxSurfaceY;
    }

    private static int scanExtraTop(LevelChunkSection[] extraTop, int extraTopStartSec, int highestExtra, int x, int z) {
        for (int ei = highestExtra; ei >= 0; ei--) {
            LevelChunkSection sec = extraTop[ei];
            if (sec == null || sec.hasOnlyAir()) continue;
            int secBaseY = (extraTopStartSec + ei) << 4;
            for (int ly = 15; ly >= 0; ly--) {
                if (!sec.getBlockState(x, ly, z).isAir()) return secBaseY + ly + 1;
            }
        }
        return Integer.MIN_VALUE;
    }
}
