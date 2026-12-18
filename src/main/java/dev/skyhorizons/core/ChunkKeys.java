package dev.skyhorizons.core;

/**
 * Single source of truth for zero-allocation 2D coordinate bit-packing and hashing.
 * Replaces 9 duplicated chunkKey/packKey/ChunkPos.asLong helpers across the legacy codebase.
 */
public final class ChunkKeys {
    private ChunkKeys() {}

    public static long pack(int x, int z) {
        return ((long) x & 0xFFFFFFFFL) | (((long) z & 0xFFFFFFFFL) << 32);
    }

    public static int x(long key) {
        return (int) key;
    }

    public static int z(long key) {
        return (int) (key >>> 32);
    }

    public static long fromBlock(int blockX, int blockZ) {
        return pack(blockX >> 4, blockZ >> 4);
    }

    public static long regionKey(int chunkX, int chunkZ) {
        return pack(chunkX >> 5, chunkZ >> 5);
    }

    public static long macroTileKey(int chunkX, int chunkZ) {
        return pack(chunkX >> 2, chunkZ >> 2);
    }

    public static long cellKey(int cellX, int cellZ) {
        return pack(cellX, cellZ);
    }

    /** Murmur3 fmix64 avalanche for lock-sharding and hash-table distribution. */
    public static long mix64(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return k;
    }

    public static int shardIndex(long key, int shardMask) {
        return (int) mix64(key) & shardMask;
    }
}
