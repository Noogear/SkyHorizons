package dev.skyhorizons.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.function.BiFunction;
import java.util.function.ToLongFunction;

/**
 * Bounded, TTL-expiring primitive-long map with lazy periodic pruning and optional monotonic merge.
 * Reused by underground wavefront hints, border spillover queues, and dedup windows.
 */
public final class ExpiringLongMap<V> {
    private final Long2ObjectOpenHashMap<V> map;
    private final ToLongFunction<V> expiryExtractor;
    private final int maxEntries;
    private final long pruneIntervalNs;
    private volatile boolean nonEmpty;
    private long lastPruneNs;

    public ExpiringLongMap(int initialCapacity, int maxEntries, long pruneIntervalNs, ToLongFunction<V> expiryExtractor) {
        this.map = new Long2ObjectOpenHashMap<>(initialCapacity);
        this.maxEntries = maxEntries;
        this.pruneIntervalNs = pruneIntervalNs;
        this.expiryExtractor = expiryExtractor;
    }

    public boolean isEmpty() {
        return !nonEmpty;
    }

    public V get(long key, long nowNs) {
        if (!nonEmpty) return null;
        synchronized (this) {
            V v = map.get(key);
            if (v == null) return null;
            if (nowNs >= expiryExtractor.applyAsLong(v)) {
                map.remove(key);
                nonEmpty = !map.isEmpty();
                return null;
            }
            return v;
        }
    }

    public V take(long key, long nowNs) {
        if (!nonEmpty) return null;
        synchronized (this) {
            V v = map.remove(key);
            nonEmpty = !map.isEmpty();
            if (v == null || nowNs >= expiryExtractor.applyAsLong(v)) return null;
            return v;
        }
    }

    /**
     * Atomically inserts or merges a value. Returns {@code true} if the entry was newly inserted
     * or modified by {@code merger} (i.e. returned a different reference from {@code existing}).
     */
    public boolean upsert(long key, V incoming, long nowNs, BiFunction<V, V, V> merger) {
        synchronized (this) {
            maybePruneLocked(nowNs);
            V existing = map.get(key);
            if (existing != null && nowNs < expiryExtractor.applyAsLong(existing)) {
                V merged = merger != null ? merger.apply(existing, incoming) : incoming;
                if (merged == existing) return false;
                map.put(key, merged);
                nonEmpty = true;
                return true;
            }
            if (map.size() >= maxEntries) {
                pruneExpiredLocked(nowNs);
                if (map.size() >= maxEntries) return false;
            }
            map.put(key, incoming);
            nonEmpty = true;
            return true;
        }
    }

    public void clear() {
        synchronized (this) {
            map.clear();
            nonEmpty = false;
        }
    }

    public int size() {
        synchronized (this) {
            return map.size();
        }
    }

    private void maybePruneLocked(long nowNs) {
        if (nowNs - lastPruneNs >= pruneIntervalNs) {
            pruneExpiredLocked(nowNs);
            lastPruneNs = nowNs;
        }
    }

    private void pruneExpiredLocked(long nowNs) {
        var it = map.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            var e = it.next();
            if (nowNs >= expiryExtractor.applyAsLong(e.getValue())) {
                it.remove();
            }
        }
        nonEmpty = !map.isEmpty();
    }
}
