package dev.skyhorizons.storage;

import dev.skyhorizons.core.ChunkKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class RegionPresenceIndexTest {

    @Test
    void handlesAnvilLinearBLinearCorruptAndMissingRegions(@TempDir Path dir) throws Exception {
        // 1. Valid Anvil .mca with chunk (0, 0) present at sector 2, length 1
        byte[] mca = new byte[4096 * 3];
        ByteBuffer.wrap(mca).putInt(0, (2 << 8) | 1);
        Files.write(dir.resolve("r.0.0.mca"), mca);

        // 2. Leaf .linear region
        Files.write(dir.resolve("r.1.0.linear"), new byte[]{1, 2, 3, 4});

        // 3. Leaf .b_linear region
        Files.write(dir.resolve("r.2.0.b_linear"), new byte[]{1, 2, 3, 4});

        // 4. Migrating region: both stale .mca and active .linear exist -> .linear wins (UNKNOWN)
        Files.write(dir.resolve("r.3.0.mca"), new byte[4096 * 2]);
        Files.write(dir.resolve("r.3.0.linear"), new byte[]{1, 2, 3, 4});

        // 5. Corrupt/truncated Anvil .mca (sector points beyond EOF) -> safe OPAQUE_REGION (UNKNOWN)
        byte[] corrupt = new byte[4096 * 2];
        ByteBuffer.wrap(corrupt).putInt(0, (99 << 8) | 2);
        Files.write(dir.resolve("r.4.0.mca"), corrupt);

        // 6. Unpadded final sector (sector 2, count 1, fileBytes = 8192 + 100) -> valid PRESENT
        byte[] unpadded = new byte[4096 * 2 + 100];
        ByteBuffer.wrap(unpadded).putInt(0, (2 << 8) | 1);
        Files.write(dir.resolve("r.5.0.mca"), unpadded);

        RegionPresenceIndex index = new RegionPresenceIndex(dir, Runnable::run, null);
        long t0 = 1_000_000L;

        assertEquals(ChunkStore.Presence.PRESENT, index.get(0, 0, t0));
        assertEquals(ChunkStore.Presence.ABSENT, index.get(1, 0, t0));
        assertEquals(ChunkStore.Presence.UNKNOWN, index.get(32, 0, t0));
        assertEquals(ChunkStore.Presence.UNKNOWN, index.get(64, 0, t0));
        assertEquals(ChunkStore.Presence.UNKNOWN, index.get(96, 0, t0));
        assertEquals(ChunkStore.Presence.UNKNOWN, index.get(128, 0, t0));
        assertEquals(ChunkStore.Presence.PRESENT, index.get(160, 0, t0));
        assertEquals(ChunkStore.Presence.ABSENT, index.get(9 * 32, 9 * 32, t0));

        // Zero-allocation two-half rotating observation window survives across half-TTL boundary
        index.observe(32, 0, true, t0);
        long tHalf = t0 + RegionPresenceIndex.OBSERVE_HALF_TTL_NS + 1_000L;
        index.observe(33, 0, false, tHalf); // triggers rotation, moving (32,0) into previousObs
        assertEquals(ChunkStore.Presence.PRESENT, index.get(32, 0, tHalf + 1));
        assertEquals(ChunkStore.Presence.ABSENT, index.get(33, 0, tHalf + 1));
    }

    @Test
    void missingRegionInNonAnvilDirectoryReturnsUnknown(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("r.0.0.linear"), new byte[]{1, 2, 3, 4});
        RegionPresenceIndex index = new RegionPresenceIndex(dir, Runnable::run, null);
        assertEquals(ChunkStore.Presence.UNKNOWN, index.get(5 * 32, 5 * 32, System.nanoTime()));
    }

    @Test
    void diffDetectsBothAdditionsAndRemovals() {
        RegionPresenceIndex.Mask prev = new RegionPresenceIndex.Mask();
        RegionPresenceIndex.Mask next = new RegionPresenceIndex.Mask();
        // Mark all 1024 slots known in both masks
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                prev.set(x, z, false);
                next.set(x, z, false);
            }
        }
        // Chunk (2, 3) stays present; (4, 5) is deleted; (6, 7) is added
        prev.set(2, 3, true);
        next.set(2, 3, true);
        prev.set(4, 5, true);
        next.set(4, 5, false);
        prev.set(6, 7, false);
        next.set(6, 7, true);

        List<Long> changed = new ArrayList<>();
        prev.diff(next, 1, -1, changed::add);

        assertEquals(2, changed.size(), "Diff must emit both added and deleted chunks");
        assertTrue(changed.contains(ChunkKeys.pack(32 + 4, -32 + 5)), "Deleted chunk must be reported");
        assertTrue(changed.contains(ChunkKeys.pack(32 + 6, -32 + 7)), "Added chunk must be reported");
    }

    @Test
    void recoversFromRuntimeExceptionAndAppliesFailureBackoff() {
        AtomicInteger probeCount = new AtomicInteger();
        Path throwingPath = (Path) Proxy.newProxyInstance(
            Path.class.getClassLoader(),
            new Class<?>[]{Path.class},
            (proxy, method, args) -> {
                if (method.getName().equals("getFileSystem")) {
                    throw new RuntimeException("simulated filesystem failure");
                }
                throw new RuntimeException("simulated path error: " + method.getName());
            }
        );
        Executor countingDirect = r -> {
            probeCount.incrementAndGet();
            r.run();
        };

        RegionPresenceIndex index = new RegionPresenceIndex(throwingPath, countingDirect, null);
        long t0 = System.nanoTime();

        assertEquals(ChunkStore.Presence.UNKNOWN, index.get(0, 0, t0));
        assertFalse(index.probing(0, 0), "probing flag must be cleared after RuntimeException");
        assertEquals(1, probeCount.get());

        // Immediate re-query within 2s failure backoff must NOT re-probe
        assertEquals(ChunkStore.Presence.UNKNOWN, index.get(0, 0, System.nanoTime()));
        assertEquals(1, probeCount.get(), "2s failure backoff must suppress immediate re-probing when mask is null");

        // Query after 2s failure backoff expires MUST re-probe
        long afterBackoff = System.nanoTime() + RegionPresenceIndex.FAILURE_BACKOFF_NS + 10_000_000L;
        assertEquals(ChunkStore.Presence.UNKNOWN, index.get(0, 0, afterBackoff));
        assertFalse(index.probing(0, 0), "probing flag must remain clean after second RuntimeException");
        assertEquals(2, probeCount.get(), "Probe must retry once 2s failure backoff expires");
    }

    @Test
    void enforcesLruRegionCap(@TempDir Path dir) {
        RegionPresenceIndex index = new RegionPresenceIndex(dir, null, null);
        long now = 1_000L;
        for (int i = 0; i < RegionPresenceIndex.MAX_ENTRIES + 200; i++) {
            index.observe(i << 5, 0, true, now);
        }
        assertTrue(index.cachedRegionCount() <= RegionPresenceIndex.MAX_ENTRIES,
            "RegionPresenceIndex must enforce bounded LRU size");
    }

    @Test
    void peekObservedReturnsObservedWithoutDiskProbe(@TempDir Path dir) {
        AtomicInteger probes = new AtomicInteger();
        RegionPresenceIndex index = new RegionPresenceIndex(dir, r -> { probes.incrementAndGet(); r.run(); }, null);
        long t0 = 5_000L;
        assertEquals(ChunkStore.Presence.UNKNOWN, index.peekObserved(10, 20, t0));
        assertEquals(0, probes.get());

        index.observe(10, 20, true, t0);
        assertEquals(ChunkStore.Presence.PRESENT, index.peekObserved(10, 20, t0 + 1));
        index.observe(11, 20, false, t0);
        assertEquals(ChunkStore.Presence.ABSENT, index.peekObserved(11, 20, t0 + 1));
        assertEquals(0, probes.get(), "peekObserved must never trigger disk probes");
    }
}
