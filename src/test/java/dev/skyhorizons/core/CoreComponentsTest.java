package dev.skyhorizons.core;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class CoreComponentsTest {

    @Test
    void chunkKeysRoundTripNegativeAndExtremeCoords() {
        int[] xs = {0, 1, -1, 15, -16, 123456, -123456, 1_875_000, -1_875_000};
        int[] zs = {0, -1, 1, -15, 16, -654321, 654321, -1_875_000, 1_875_000};
        for (int x : xs) {
            for (int z : zs) {
                long k = ChunkKeys.pack(x, z);
                assertEquals(x, ChunkKeys.x(k));
                assertEquals(z, ChunkKeys.z(k));
                assertEquals(ChunkKeys.pack(x >> 5, z >> 5), ChunkKeys.regionKey(x, z));
                assertEquals(ChunkKeys.pack(x >> 2, z >> 2), ChunkKeys.macroTileKey(x, z));
                assertEquals(ChunkKeys.pack(x >> 3, z >> 3), ChunkKeys.cellKeyFromChunk(x, z));
            }
        }
    }

    @Test
    void shardedLongCacheEvictsAndTracksSize() {
        var cache = new ShardedLongCache<String>(256);
        for (int i = 0; i < 512; i++) {
            cache.put(i, "v" + i);
        }
        assertTrue(cache.size() <= 256, "Bounded capacity should cap total entries");
        cache.put(999L, "pinned");
        assertEquals("pinned", cache.get(999L));
        cache.remove(999L);
        assertNull(cache.get(999L));
        cache.clear();
        assertEquals(0, cache.size());
    }

    @Test
    void expiringLongMapHonorsTtlAndTake() {
        record Entry(String value, long expiryNs) {}
        var map = new ExpiringLongMap<Entry>(8, 16, 100L, Entry::expiryNs);
        map.upsert(1L, new Entry("a", 1_000L), 100L, (oldV, newV) -> newV);
        map.upsert(2L, new Entry("b", 2_000L), 200L, (oldV, newV) -> newV);
        assertEquals("a", map.get(1L, 500L).value());
        assertNull(map.get(1L, 1_200L), "Entry must expire after TTL");
        assertEquals("b", map.take(2L, 1_150L).value());
        assertNull(map.get(2L, 1_160L));
    }

    @Test
    void expiringLongMapRemovesOnNullMergerAndHandlesNegativeNanoTime() {
        record Entry(String value, long expiryNs) {}
        var map = new ExpiringLongMap<Entry>(8, 16, 100L, Entry::expiryNs);
        assertTrue(map.upsert(1L, new Entry("a", 1_000L), 100L, null));
        assertTrue(map.upsert(1L, new Entry("b", 2_000L), 200L, (oldV, newV) -> null));
        assertNull(map.get(1L, 200L), "Null merger result must remove entry");
        assertEquals(0, map.size());
        assertTrue(map.isEmpty());

        var negMap = new ExpiringLongMap<Entry>(8, 16, 100L, Entry::expiryNs);
        assertTrue(negMap.upsert(10L, new Entry("neg1", -400L), -500L, (o, n) -> n));
        assertEquals("neg1", negMap.get(10L, -450L).value());
        // Advance past expiry and pruneIntervalNs while still negative
        assertTrue(negMap.upsert(20L, new Entry("neg2", -100L), -200L, (o, n) -> n));
        assertEquals(1, negMap.size(), "Periodic prune must work with negative nanoTime");
        assertNull(negMap.get(10L, -200L));
        assertEquals("neg2", negMap.get(20L, -150L).value());
        assertNull(negMap.get(20L, -100L));
    }

    @Test
    void tokenBucketLocalAndSharedRespectRateAndRefund() {
        TokenBucket local = TokenBucket.local(10_000L);
        long t0 = 1_000_000_000L;
        assertTrue(local.spend(500, t0));
        local.refund(200);
        assertTrue(local.spend(200, t0));

        TokenBucket shared = TokenBucket.shared(10_000L);
        assertTrue(shared.spend(1_000, t0));
        shared.refund(1_000);
        assertTrue(shared.spend(1_000, t0));
    }

    @Test
    void tokenBucketSharedPreservesSubTokenTimeAndAllowsOversizedFrames() {
        TokenBucket shared = TokenBucket.shared(10_000L); // burst = 65_536
        long t = 1_000_000_000L;
        assertTrue(shared.spend(65_536, t));
        assertFalse(shared.spend(1, t));

        // 1,000 calls at 1,000 ns intervals = 1 ms total -> 10 tokens at 10,000 B/s
        // Each individual step is 0.01 tokens (< 1 token), so dropping sub-token time would yield 0 tokens.
        int spent = 0;
        for (int i = 0; i < 1_000; i++) {
            t += 1_000L;
            if (shared.spend(1, t)) {
                spent++;
            }
        }
        assertEquals(10, spent, "High-frequency sub-token calls must accumulate tokens without loss");

        // Refill to full burst (10 seconds later) and verify oversized frame (> 65_536) does not deadlock
        t += 10_000_000_000L;
        assertTrue(shared.spend(120_000, t), "Oversized frame should be allowed when shared bucket is at full burst");
        assertFalse(shared.spend(1, t), "Oversized frame should drain shared bucket to 0");

        TokenBucket local = TokenBucket.local(10_000L);
        long tl = 1_000_000_000L;
        assertTrue(local.spend(120_000, tl), "Oversized frame should be allowed when local bucket is at full burst");
        assertFalse(local.spend(1, tl), "Oversized frame should drain local bucket to 0");
    }

    @Test
    void dirtyThrottleAnchorsDeadlinesTripsHotOnlyOnTripAndResetsAfterQuietPeriod() {
        assertEquals(8_000_000_000L, DirtyThrottle.DEFAULT_COLD_REFRESH_NS);
        var cfg = new DirtyThrottle.Config(100L, 500L, 1_000L);
        var throttle = new DirtyThrottle(cfg);
        long pos = ChunkKeys.pack(3, -4);

        long d1 = throttle.onDirty(pos, 100L);
        assertEquals(200L, d1, "First edit uses cold refresh delay");
        // Continuous dirty events must NOT push out the anchored deadline (no starvation)
        assertEquals(200L, throttle.onDirty(pos, 150L));
        assertEquals(200L, throttle.onDirty(pos, 199L));
        assertFalse(throttle.isHot(pos, 199L), "onDirty must not auto-escalate to HOT");

        throttle.onRebuildStart(pos, 200L);

        // Rapid follow-up onDirty stays COLD (only trip() escalates to HOT)
        long d2 = throttle.onDirty(pos, 250L);
        assertEquals(350L, d2, "Rapid onDirty must remain cold without trip()");
        assertFalse(throttle.isHot(pos, 250L));
        throttle.onRebuildStart(pos, 350L);

        // trip() escalates to HOT and anchors hot deadline
        long d3 = throttle.trip(pos, 400L);
        assertEquals(900L, d3, "trip() escalates to hot refresh delay");
        assertTrue(throttle.isHot(pos, 400L));
        assertEquals(900L, throttle.onDirty(pos, 600L), "Hot deadline remains anchored");
        throttle.onRebuildStart(pos, 900L);

        // Still hot before quietResetNs elapses after lastRefresh
        assertTrue(throttle.isHot(pos, 1_899L));
        // After quiet period, resets back to cold refresh delay
        assertFalse(throttle.isHot(pos, 1_900L));
        assertEquals(2_000L, throttle.onDirty(pos, 1_900L));
    }

    @Test
    void dirtyThrottleEnforcesLruCapAndValidatesConfig() {
        assertThrows(IllegalArgumentException.class, () -> new DirtyThrottle.Config(-1L, 100L, 100L));
        assertThrows(IllegalArgumentException.class, () -> new DirtyThrottle.Config(200L, 100L, 100L));
        assertThrows(IllegalArgumentException.class, () -> new DirtyThrottle.Config(100L, 200L, -1L));

        var throttle = new DirtyThrottle(new DirtyThrottle.Config(100L, 500L, 1_000L));
        throttle.trip(0L, 10L);
        throttle.trip(1L, 10L);
        // Touch key 0 so key 1 becomes the LRU entry
        throttle.onDirty(0L, 20L);
        for (int i = 2; i < DirtyThrottle.MAX_ENTRIES + 1; i++) {
            throttle.onDirty(i, 30L);
        }
        assertEquals(DirtyThrottle.MAX_ENTRIES, throttle.size(), "DirtyThrottle must cap size at 16,384");
        assertTrue(throttle.isHot(0L, 40L), "Recently touched entry must be retained");
        assertFalse(throttle.isHot(1L, 40L), "Least recently used entry must be evicted");
    }

    @Test
    void chunkSpiralCoversAllOffsetsWithoutDuplicates() {
        long[] offsets = ChunkSpiral.offsets(5, 0);
        Set<Long> seen = new HashSet<>();
        for (long p : offsets) {
            assertTrue(seen.add(p), "Spiral must not contain duplicate offsets");
            int dx = ChunkKeys.x(p);
            int dz = ChunkKeys.z(p);
            assertTrue(ChunkSpiral.within(dx, dz, 5));
        }
        assertTrue(seen.size() > 50);
    }

    @Test
    void scratchPoolTracksClosesAndRecreatesAfterClosePool() {
        AtomicInteger closed = new AtomicInteger();
        var pool = ScratchPool.of(Object::new, ignored -> closed.incrementAndGet());
        Object first = pool.get();
        assertNotNull(first);
        assertSame(first, pool.get());

        pool.closePool();
        assertEquals(1, closed.get());

        Object second = pool.get();
        assertNotNull(second);
        assertNotSame(first, second, "Same thread must receive a fresh instance after closePool()");
        assertSame(second, pool.get());

        pool.closePool();
        assertEquals(2, closed.get());
    }

    @Test
    void pluginConfigParsesDefaultsAndPermissions() {
        var stream = getClass().getClassLoader().getResourceAsStream("config.yml");
        assertNotNull(stream, "config.yml resource must be present");
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8));
        yml.set("horizon-distance", 24);
        yml.set("workers", 2);

        PluginConfig cfg = PluginConfig.read(yml);
        assertEquals(24, cfg.distance());
        assertEquals(2, cfg.workers());
        assertEquals(9, cfg.templateCompressionLevel());
        assertEquals(32, PluginConfig.distanceFor("skyhorizons.distance.32"));
        assertEquals(0, PluginConfig.distanceFor("skyhorizons.distance.invalid"));
        assertTrue(cfg.terrainSynthesis().enabled());
        assertEquals(1, cfg.terrainSynthesis().workers());
        assertTrue(cfg.terrainSynthesis().structures());
        assertTrue(cfg.terrainSynthesis().trees());

        yml.set("terrain-synthesis.enabled", false);
        yml.set("terrain-synthesis.workers", 4);
        yml.set("terrain-synthesis.structures", false);
        yml.set("terrain-synthesis.trees", false);
        PluginConfig disabled = PluginConfig.read(yml);
        assertFalse(disabled.terrainSynthesis().enabled());
        assertEquals(4, disabled.terrainSynthesis().workers());
        assertFalse(disabled.terrainSynthesis().structures());
        assertFalse(disabled.terrainSynthesis().trees());

        yml.set("terrain-synthesis.enabled", true);
        yml.set("terrain-synthesis.disabled-worlds", java.util.List.of("Skyblock_World"));
        yml.set("far-players.disabled-worlds", java.util.List.of("Lobby_World"));
        PluginConfig perWorld = PluginConfig.read(yml);
        assertFalse(perWorld.terrainSynthesis().isEnabledIn("skyblock_world"));
        assertTrue(perWorld.terrainSynthesis().isEnabledIn("world"));
        assertFalse(perWorld.farPlayers().isEnabledIn("lobby_world"));
        assertTrue(perWorld.farPlayers().isEnabledIn("world"));
    }

    @Test
    void expiringLongMapMutateOrPutAvoidsCreatorAllocationOnHit() {
        final class Box {
            int count;
            long expiryNs;
            Box(int c, long exp) { this.count = c; this.expiryNs = exp; }
        }
        var map = new ExpiringLongMap<Box>(8, 16, 100L, b -> b.expiryNs);
        AtomicInteger creations = new AtomicInteger();

        assertTrue(map.mutateOrPut(7L, 100L, () -> {
            creations.incrementAndGet();
            return new Box(1, 500L);
        }, b -> b.count++));
        assertEquals(1, creations.get());
        assertEquals(1, map.get(7L, 200L).count);

        assertFalse(map.mutateOrPut(7L, 250L, () -> {
            creations.incrementAndGet();
            return new Box(99, 999L);
        }, b -> {
            b.count++;
            b.expiryNs = 750L;
        }));
        assertEquals(1, creations.get(), "Hit path must not invoke creator");
        assertEquals(2, map.get(7L, 600L).count);

        // After expiry, creator runs again
        assertTrue(map.mutateOrPut(7L, 800L, () -> {
            creations.incrementAndGet();
            return new Box(10, 1_200L);
        }, b -> b.count++));
        assertEquals(2, creations.get());
        assertEquals(10, map.get(7L, 900L).count);
    }

    @Test
    void longCooldownMapDedupsExpiresPrunesAndHandlesNegativeNanoTime() {
        var cooldown = new LongCooldownMap(4, 8, 100L);
        assertTrue(cooldown.tryAcquire(1L, -500L, 50L));
        assertFalse(cooldown.tryAcquire(1L, -460L, 50L), "Active key within cooldown must be rejected");
        assertTrue(cooldown.tryAcquire(1L, -450L, 50L), "Expired key must be re-acquirable");

        // Fill up to maxEntries and verify cap enforcement
        for (long k = 2; k <= 12; k++) {
            assertTrue(cooldown.tryAcquire(k, 1_000L, 500L));
        }
        assertTrue(cooldown.size() <= 8, "LongCooldownMap must enforce maxEntries bound");
        cooldown.clear();
        assertEquals(0, cooldown.size());
    }

    @Test
    void scratchPoolRethrowsErrorFromCloser() {
        var pool = ScratchPool.of(Object::new, ignored -> { throw new AssertionError("boom"); });
        assertNotNull(pool.get());
        assertThrows(AssertionError.class, pool::closePool);
    }

    @Test
    void boundedLongLruMapsEvictOldestAndRespectTouchOrder() {
        var objMap = new BoundedLongLruMap<String>(2);
        assertEquals("a", objMap.getOrCreate(1L, () -> "a"));
        assertEquals("b", objMap.getOrCreate(2L, () -> "b"));
        assertEquals("a", objMap.touch(1L)); // 2 becomes LRU
        assertEquals("c", objMap.getOrCreate(3L, () -> "c"));
        assertEquals(2, objMap.size());
        assertEquals("a", objMap.peek(1L));
        assertNull(objMap.peek(2L), "LRU entry must be evicted");
        assertEquals("c", objMap.peek(3L));

        var longMap = new BoundedLong2LongLruMap(2, Long.MIN_VALUE);
        longMap.put(10L, 100L);
        longMap.put(20L, 200L);
        assertEquals(100L, longMap.touch(10L)); // 20 becomes LRU
        longMap.put(30L, 300L);
        assertEquals(2, longMap.size());
        assertEquals(100L, longMap.peek(10L));
        assertEquals(Long.MIN_VALUE, longMap.peek(20L), "LRU entry must be evicted");
        assertEquals(300L, longMap.peek(30L));
    }
}
