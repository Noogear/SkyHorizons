package dev.skyhorizons.chunk.synth;

import dev.skyhorizons.chunk.SkyChunkEncoder;
import net.minecraft.world.level.chunk.DataLayer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class SynthPipelineTest {
    @Test void undergroundHintIndexMergesRangesAndExpiresByTtl() {
        var idx = new UndergroundPortalIndex();
        assertTrue(idx.isEmpty());
        long t0 = 1_000_000_000L;
        assertNull(idx.get(10, -20, t0));

        assertTrue(idx.register(10, -20, -48, -16, List.of(), t0));
        assertFalse(idx.isEmpty());
        var h1 = idx.get(10, -20, t0 + 1_000L);
        assertNotNull(h1);
        assertEquals(-48, h1.minY());
        assertEquals(-16, h1.maxY());

        assertFalse(idx.register(10, -20, -40, -20, List.of(), t0 + 5_000_000_000L));

        assertTrue(idx.register(10, -20, -64, 0, List.of(), t0 + 10_000_000_000L));
        var h2 = idx.get(10, -20, t0 + 10_000_000_000L);
        assertNotNull(h2);
        assertEquals(-64, h2.minY());
        assertEquals(0, h2.maxY());

        assertNull(idx.get(10, -20, t0 + 10_000_000_000L + UndergroundPortalIndex.HINT_TTL_NS + 1L));
        assertTrue(idx.isEmpty());
    }

    @Test void chunkBorderIndexSpilloverAndCoherentFastPaths() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var border = new ChunkBorderIndex();

        var leaves = net.minecraft.world.level.block.Blocks.OAK_LEAVES.defaultBlockState();
        var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        border.recordSpillover(5, 6, 1, 80, 2, air);
        border.recordSpillover(5, 6, 1, 80, 2, leaves);
        var taken = border.takeSpillover(5, 6);
        assertNotNull(taken);
        assertEquals(1, taken.size());
        assertEquals(1, taken.getFirst().x());
        assertEquals(80, taken.getFirst().y());
        assertEquals(2, taken.getFirst().z());
        assertSame(leaves, taken.getFirst().state());
        assertNull(border.takeSpillover(5, 6));

        assertFalse(border.hasCoherentVoidNeighbors(10, 10));
        border.publishSynthetic(10, 9, null, 24, ChunkBorderIndex.TAG_VOID, null);
        assertFalse(border.hasCoherentVoidNeighbors(10, 10));
        border.publishSynthetic(11, 10, null, 24, ChunkBorderIndex.TAG_VOID, null);
        assertTrue(border.hasCoherentVoidNeighbors(10, 10));

        var snap = new SkyChunkEncoder.Snapshot(24);
        var layer = new DataLayer();
        layer.set(0, 5, 7, 14);
        layer.set(15, 5, 7, 12);
        layer.set(3, 5, 0, 1);
        snap.block[3] = layer;
        border.publishSynthetic(20, 20, snap, 24, ChunkBorderIndex.TAG_NORMAL, null);
        var sum = border.get(20, 20);
        assertNotNull(sum);
        assertNull(sum.lightOnFace(ChunkBorderIndex.DIR_N));
        assertNotNull(sum.lightOnFace(ChunkBorderIndex.DIR_W));
        assertEquals(1, sum.lightOnFace(ChunkBorderIndex.DIR_W).length);
        assertNotNull(sum.lightOnFace(ChunkBorderIndex.DIR_E));
        assertEquals(1, sum.lightOnFace(ChunkBorderIndex.DIR_E).length);
    }

    @Test void undergroundHintIndexWavefrontHopPreservesMinHopAndDirection() {
        var idx = new UndergroundPortalIndex();
        long t0 = 5_000_000_000L;
        assertTrue(idx.register(3, 4, -48, -16, List.of(), 2, 1, 0, t0));
        var h1 = idx.get(3, 4, t0 + 10);
        assertNotNull(h1);
        assertEquals(2, h1.hop());
        assertEquals(1, h1.dirX());
        assertEquals(0, h1.dirZ());

        assertTrue(idx.register(3, 4, -64, -16, List.of(), 1, 0, -1, t0 + 20));
        var h2 = idx.get(3, 4, t0 + 30);
        assertNotNull(h2);
        assertEquals(1, h2.hop());
        assertEquals(-64, h2.minY());
    }

    @Test void syntheticStructureCacheEmptyStartsSkipBeardifier() {
        assertFalse(StructureIndex.needsBeardifier(List.of()));
    }
}
