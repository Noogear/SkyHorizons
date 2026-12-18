package dev.skyhorizons.synth;

import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure vertical band planner for 3D noise synthesis: computes tight surface bands and
 * decides whether an underground wavefront hint merges into the primary band or runs as a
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

    Plan plan(
        boolean hasEstimate,
        int minEst,
        int maxEst,
        List<StructureStart> affectingStarts,
        UndergroundWavefront.Hint ugHint
    ) {
        int bandMinY = minY;
        int bandHeight = worldHeight;
        boolean bandLimited = false;

        if (topology.supportsSurfaceBand() && hasEstimate) {
            int bMinEst = minEst;
            int bMaxEst = maxEst;
            for (int i = 0, n = affectingStarts.size(); i < n; i++) {
                BoundingBox bb = affectingStarts.get(i).getBoundingBox();
                if (bb.minY() < bMinEst) bMinEst = bb.minY();
                if (bb.maxY() > bMaxEst) bMaxEst = bb.maxY();
            }
            int bMin = Math.max(minY, ((Math.min(bMinEst - 16, seaLevel - 16)) >> 4) << 4);
            int bMax = topology.hasHighAltitudeTerrain()
                ? topology.activeTopY()
                : Math.min(worldTop, (((Math.max(bMaxEst + 16, seaLevel + 16)) + 15) >> 4) << 4);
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
