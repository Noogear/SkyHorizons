package dev.skyhorizons.synth;

import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure vertical band planner for 3D noise synthesis: computes tight surface bands using
 * neighbor-confirmed height envelopes (with exact per-chunk ceiling-hit self-expansion as safety net)
 * and decides whether an underground wavefront hint merges into the primary band or runs as a
 * disjoint lower band beneath a 16-block airtight barrier.
 */
final class BandPlanner {
    record Plan(
        int bandMinY,
        int bandHeight,
        boolean bandLimited,
        boolean dualBandDisjoint,
        boolean ugMerged,
        int ugMinY,
        int ugMaxY,
        List<StructureStart> mergedStarts
    ) {}

    private final WorldTopology topology;
    private final int minY;
    private final int worldHeight;
    private final int worldTop;
    private final int seaLevel;

    BandPlanner(WorldTopology topology) {
        this.topology = topology;
        this.minY = topology.minY();
        this.worldHeight = topology.worldHeight();
        this.worldTop = minY + worldHeight;
        this.seaLevel = topology.seaLevel();
    }

    Plan plan(SynthScratch sc) {
        List<StructureStart> affectingStarts = sc.affectingStarts;
        UndergroundWavefront.Hint ugHint = sc.ugHint;
        int bandMinY = minY;
        int bandHeight = worldHeight;
        boolean bandLimited = false;

        if (topology.supportsSurfaceBand() && sc.hasEstimate) {
            int bMinEst = sc.minEst;
            int bMaxEst = sc.maxEst;
            for (int i = 0, n = affectingStarts.size(); i < n; i++) {
                BoundingBox bb = affectingStarts.get(i).getBoundingBox();
                if (bb.minY() < bMinEst) bMinEst = bb.minY();
                if (bb.maxY() > bMaxEst) bMaxEst = bb.maxY();
            }

            // P0: When >=2 neighbors confirm smooth, consistent terrain, tighten vertical band padding
            // from +24/-16 to +8/-8 (and seaLevel +1); any sudden cliff is caught by exact top-layer check.
            boolean smoothNeighbors = affectingStarts.isEmpty()
                && !topology.hasHighAltitudeTerrain()
                && sc.neighborHeightHits >= 2
                && (sc.neighborMaxSurfaceY - sc.neighborMinSurfaceY) <= 16
                && bMinEst >= sc.neighborMinSurfaceY - 12
                && bMaxEst <= sc.neighborMaxSurfaceY + 12;

            int downPad = smoothNeighbors ? 8 : 16;
            int upPad = smoothNeighbors ? 12 : 24;
            int seaTopPad = smoothNeighbors ? 2 : 16;

            int bMin = Math.max(minY, ((Math.min(bMinEst - downPad, seaLevel - downPad)) >> 4) << 4);
            int bMax = topology.hasHighAltitudeTerrain()
                ? topology.activeTopY()
                : Math.min(worldTop, (((Math.max(bMaxEst + upPad, seaLevel + seaTopPad)) + 15) >> 4) << 4);
            if (bMax - bMin < 32) {
                bMax = Math.min(worldTop, bMin + 32);
                bMin = Math.max(minY, bMax - 32);
            }
            if (bMin > minY || bMax < worldTop) {
                bandMinY = bMin;
                bandHeight = bMax - bMin;
                bandLimited = true;
            }
        } else if (topology.activeTopY() < worldTop) {
            bandMinY = minY;
            bandHeight = topology.activeTopY() - minY;
            bandLimited = true;
        }

        boolean dualBandDisjoint = false;
        boolean ugMerged = false;
        int ugMinY = 0;
        int ugMaxY = 0;
        List<StructureStart> finalStarts = affectingStarts;

        if (topology.supportsUndergroundHints() && ugHint != null) {
            ugMinY = Math.max(minY, (ugHint.minY() >> 4) << 4);
            ugMaxY = Math.min(worldTop, ((ugHint.maxY() + 15) >> 4) << 4);
            if (ugMaxY - ugMinY < 32) {
                ugMaxY = Math.min(worldTop, ugMinY + 32);
                ugMinY = Math.max(minY, ugMaxY - 32);
            }
            if (!bandLimited || ugMaxY + 16 >= bandMinY) {
                int mergedMin = Math.min(bandMinY, ugMinY);
                int mergedMax = Math.max(bandMinY + bandHeight, ugMaxY);
                bandMinY = mergedMin;
                bandHeight = mergedMax - mergedMin;
                bandLimited = (bandMinY > minY || mergedMax < worldTop);
                if (!ugHint.starts().isEmpty()) {
                    if (finalStarts.isEmpty()) {
                        finalStarts = ugHint.starts();
                    } else {
                        ArrayList<StructureStart> combined = new ArrayList<>(finalStarts.size() + ugHint.starts().size());
                        combined.addAll(finalStarts);
                        for (StructureStart s : ugHint.starts()) {
                            if (!combined.contains(s)) combined.add(s);
                        }
                        finalStarts = combined;
                    }
                }
                ugMerged = true;
            } else {
                dualBandDisjoint = true;
            }
        }

        return new Plan(bandMinY, bandHeight, bandLimited, dualBandDisjoint, ugMerged, ugMinY, ugMaxY, finalStarts);
    }
}
