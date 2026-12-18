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
    void dirtyThrottleEscalatesAndResetsAfterQuietPeriod() {
        var cfg = new DirtyThrottle.Config(100L, 500L, 1_000L);
        var throttle = new DirtyThrottle(cfg);
        long pos = ChunkKeys.pack(3, -4);

        long d1 = throttle.onDirty(pos, 100L);
        assertEquals(200L, d1, "First edit uses cold refresh delay");
        throttle.onRebuildStart(pos, 200L);

        long d2 = throttle.onDirty(pos, 250L);
        assertEquals(750L, d2, "Rapid follow-up escalates to hot refresh delay");

        long d3 = throttle.onDirty(pos, 3_000L);
        assertEquals(3_100L, d3, "After quiet period, resets back to cold refresh delay");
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
    void scratchPoolTracksAndClosesResources() {
        AtomicInteger closed = new AtomicInteger();
        var pool = ScratchPool.of(() -> new Object(), ignored -> closed.incrementAndGet());
        assertNotNull(pool.get());
        pool.closePool();
        assertEquals(1, closed.get());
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
}
