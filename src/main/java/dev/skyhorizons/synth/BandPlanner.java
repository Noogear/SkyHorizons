package dev.skyhorizons.synth;

import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.List;

/**
 * Pure vertical surface band planner for fallback 3D noise synthesis: computes tight surface bands
 * using surface estimates and neighbor height envelopes (with exact per-chunk ceiling-hit expansion).
 */
final class BandPlanner {
    record Plan(int bandMinY, int bandHeight, boolean bandLimited) {}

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

        return new Plan(bandMinY, bandHeight, bandLimited);
    }
}
