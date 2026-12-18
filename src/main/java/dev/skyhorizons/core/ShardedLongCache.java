package dev.skyhorizons.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;

import java.util.function.LongFunction;

/**
 * 16-shard bounded LRU cache keyed by primitive {@code long} (e.g. packed chunk or tile coordinates).
 * Eliminates duplicated sharded LRU boilerplate across border, structure, and region indexes.
 */
public final class ShardedLongCache<V> {
    private static final int SHARDS = 16;
    private static final int SHARD_MASK = SHARDS - 1;

    private final Shard<V>[] shards;
    private final int maxPerShard;

    private static final class Shard<V> {
        final Long2ObjectLinkedOpenHashMap<V> map;

        Shard(int initialCapacity) {
            this.map = new Long2ObjectLinkedOpenHashMap<>(initialCapacity);
        }
    }

    @SuppressWarnings("unchecked")
    public ShardedLongCache(int totalCapacity) {
        this.maxPerShard = Math.max(4, (totalCapacity + SHARDS - 1) / SHARDS);
        this.shards = new Shard[SHARDS];
        int init = Math.min(32, maxPerShard);
        for (int i = 0; i < SHARDS; i++) {
            shards[i] = new Shard<>(init);
        }
    }

    private Shard<V> shard(long key) {
        return shards[ChunkKeys.shardIndex(key, SHARD_MASK)];
    }

    public V get(long key) {
        Shard<V> s = shard(key);
        synchronized (s) {
            return s.map.getAndMoveToLast(key);
        }
    }

    public V peek(long key) {
        Shard<V> s = shard(key);
        synchronized (s) {
            return s.map.get(key);
        }
    }

    public void put(long key, V value) {
        Shard<V> s = shard(key);
        synchronized (s) {
            s.map.putAndMoveToLast(key, value);
            if (s.map.size() > maxPerShard) {
                s.map.removeFirst();
            }
        }
    }

    public V getOrCompute(long key, LongFunction<V> computer) {
        V existing = get(key);
        if (existing != null) return existing;
        V computed = computer.apply(key);
        if (computed == null) return null;
        Shard<V> s = shard(key);
        synchronized (s) {
            V raced = s.map.getAndMoveToLast(key);
            if (raced != null) return raced;
            s.map.putAndMoveToLast(key, computed);
            if (s.map.size() > maxPerShard) {
                s.map.removeFirst();
            }
            return computed;
        }
    }

    public V remove(long key) {
        Shard<V> s = shard(key);
        synchronized (s) {
            return s.map.remove(key);
        }
    }

    public void clear() {
        for (Shard<V> s : shards) {
            synchronized (s) {
                s.map.clear();
            }
        }
    }

    public int size() {
        int total = 0;
        for (Shard<V> s : shards) {
            synchronized (s) {
                total += s.map.size();
            }
        }
        return total;
    }
}
