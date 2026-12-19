package dev.skyhorizons.nms;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RegionStorageProbeTest {

    /** Simulates a Leaf/Luminol/DivineMC AbstractRegionFile interface (distinct from vanilla RegionFile). */
    public interface FakeAbstractRegionFile {
        boolean hasChunk(ChunkPos pos);
    }

    /** Simulates a fork-patched RegionFileStorage returning AbstractRegionFile instead of RegionFile. */
    public interface FakeLinearRegionStorage {
        boolean moonrise$doesRegionFileNotExistNoIO(int chunkX, int chunkZ);
        FakeAbstractRegionFile moonrise$getRegionFileIfLoaded(int chunkX, int chunkZ);
    }

    @Test
    void bindsDynamicProbeForAbstractRegionFileForksWithoutNoSuchMethodError() {
        FakeAbstractRegionFile loadedRegion = pos -> pos.x() == 3 && pos.z() == -2;
        FakeLinearRegionStorage storage = new FakeLinearRegionStorage() {
            @Override
            public boolean moonrise$doesRegionFileNotExistNoIO(int chunkX, int chunkZ) {
                return chunkX == 100 && chunkZ == 100;
            }

            @Override
            public FakeAbstractRegionFile moonrise$getRegionFileIfLoaded(int chunkX, int chunkZ) {
                return (chunkX >> 5) == 0 && (chunkZ >> 5) == -1 ? loadedRegion : null;
            }
        };

        NmsBridge.RegionStorageProbe probe = NmsBridge.bindRegionStorageProbe(storage);
        assertNotNull(probe, "Fork storage returning AbstractRegionFile must bind DynamicRegionProbe");
        assertEquals(-1, probe.probe(100, 100), "noIO missing region must report ABSENT (-1)");
        assertEquals(0, probe.probe(64, 64), "unloaded region must report UNKNOWN (0)");
        assertEquals(1, probe.probe(3, -2), "present chunk in loaded AbstractRegionFile must report PRESENT (+1)");
        assertEquals(-1, probe.probe(4, -2), "missing chunk in loaded AbstractRegionFile must report ABSENT (-1)");
    }

    @Test
    void returnsNullForUnrelatedOrMissingStorage() {
        assertNull(NmsBridge.bindRegionStorageProbe(null));
        assertNull(NmsBridge.bindRegionStorageProbe(new Object()));
    }
}
