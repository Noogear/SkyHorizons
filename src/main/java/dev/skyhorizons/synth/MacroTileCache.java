package dev.skyhorizons.synth;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ShardedLongCache;
import dev.skyhorizons.nms.MacroDensitySampler;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded 4x4 chunk Macro-Tile cache with per-tile single-flight deduplication.
 *
 * <p>Each tile stores the coarse 3D density grid and 16x16 surface biome grid for 16 chunks
 * (~11 KiB/tile = ~690 bytes/chunk), acting both as a 16x amortization buffer for concurrent
 * synthesis workers and as a compact secondary geometry cache when encoded wire frames are evicted
 * from {@code FrameCache}.</p>
 */
public final class MacroTileCache {
    public static final int DEFAULT_MAX_TILES = 512; // 8,192 chunks (~5.6 MiB)

    private final MacroDensitySampler sampler;
    private final int worldMinY;
    private final int worldTopY;
    private final int seaLevel;
    private final boolean allowBandTightening;
    private final ShardedLongCache<MacroDensitySampler.TileData> cache;
    private final ConcurrentHashMap<Long, CompletableFuture<MacroDensitySampler.TileData>> inFlight =
        new ConcurrentHashMap<>(64);
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();

    public MacroTileCache(MacroDensitySampler sampler, WorldTopology topology) {
        this(
            sampler,
            topology.minY(),
            topology.activeTopY(),
            topology.seaLevel(),
            topology.supportsSurfaceBand(),
            DEFAULT_MAX_TILES
        );
    }

    public MacroTileCache(
        MacroDensitySampler sampler, int worldMinY, int worldTopY, int seaLevel,
        boolean allowBandTightening, int maxTiles
    ) {
        this.sampler = sampler;
        this.worldMinY = worldMinY;
        this.worldTopY = worldTopY;
        this.seaLevel = seaLevel;
        this.allowBandTightening = allowBandTightening;
        this.cache = new ShardedLongCache<>(Math.max(16, maxTiles));
    }

    public MacroDensitySampler sampler() { return sampler; }
    public long hits() { return hits.get(); }
    public long misses() { return misses.get(); }

    /** Returns the cached 4x4 Macro-Tile containing chunk {@code (cx, cz)}, computing it once across concurrent workers. */
    public MacroDensitySampler.TileData getOrComputeForChunk(int cx, int cz) {
        return getOrComputeTile(cx >> 2, cz >> 2);
    }

    public MacroDensitySampler.TileData getOrComputeTile(int tileX, int tileZ) {
        long key = ChunkKeys.pack(tileX, tileZ);
        MacroDensitySampler.TileData cached = cache.get(key);
        if (cached != null) {
            hits.incrementAndGet();
            return cached;
        }

        CompletableFuture<MacroDensitySampler.TileData> created = new CompletableFuture<>();
        CompletableFuture<MacroDensitySampler.TileData> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) {
            hits.incrementAndGet();
            return existing.join();
        }

        misses.incrementAndGet();
        try {
            // Double-check after winning single-flight slot in case a previous owner just published and removed.
            MacroDensitySampler.TileData raced = cache.get(key);
            if (raced != null) {
                created.complete(raced);
                return raced;
            }
            MacroDensitySampler.TileData computed = sampler.sampleMacroTile(
                tileX, tileZ, worldMinY, worldTopY, seaLevel, allowBandTightening
            );
            cache.put(key, computed);
            created.complete(computed);
            return computed;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(key, created);
        }
    }
}
