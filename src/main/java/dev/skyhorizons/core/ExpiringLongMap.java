package dev.skyhorizons.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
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
    private long lastPruneNs = Long.MIN_VALUE;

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
            if (nowNs - expiryExtractor.applyAsLong(v) >= 0L) {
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
            if (v == null || nowNs - expiryExtractor.applyAsLong(v) >= 0L) return null;
            return v;
        }
    }

    /**
     * Atomically mutates an existing non-expired entry in-place (avoiding any container allocation on hit),
     * or lazily creates and inserts a new entry via {@code creator} on miss.
     *
     * @return {@code true} if a new entry was inserted, {@code false} if an existing entry was mutated or capacity was full.
     */
    public boolean mutateOrPut(long key, long nowNs, Supplier<V> creator, Consumer<V> mutator) {
        synchronized (this) {
            maybePruneLocked(nowNs);
            V existing = map.get(key);
            if (existing != null && nowNs - expiryExtractor.applyAsLong(existing) < 0L) {
                mutator.accept(existing);
                return false;
            }
            if (map.size() >= maxEntries) {
                pruneExpiredLocked(nowNs);
                if (map.size() >= maxEntries) return false;
            }
            V created = creator.get();
            if (created == null) {
                if (existing != null) {
                    map.remove(key);
                    nonEmpty = !map.isEmpty();
                }
                return false;
            }
            map.put(key, created);
            nonEmpty = true;
            return true;
        }
    }

    /**
     * Atomically inserts or merges a value. Returns {@code true} if the entry was newly inserted,
     * modified, or removed by {@code merger} (i.e. returned a different reference from {@code existing}).
     */
    public boolean upsert(long key, V incoming, long nowNs, BiFunction<V, V, V> merger) {
        synchronized (this) {
            maybePruneLocked(nowNs);
            V existing = map.get(key);
            if (existing != null && nowNs - expiryExtractor.applyAsLong(existing) < 0L) {
                V merged = merger != null ? merger.apply(existing, incoming) : incoming;
                if (merged == existing) return false;
                if (merged == null) {
                    map.remove(key);
                    nonEmpty = !map.isEmpty();
                    return true;
                }
                map.put(key, merged);
                nonEmpty = true;
                return true;
            }
            if (incoming == null) {
                if (existing != null) {
                    map.remove(key);
                    nonEmpty = !map.isEmpty();
                }
                return false;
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
        if (lastPruneNs == Long.MIN_VALUE || nowNs - lastPruneNs >= pruneIntervalNs) {
            pruneExpiredLocked(nowNs);
            lastPruneNs = nowNs;
        }
    }

    private void pruneExpiredLocked(long nowNs) {
        var it = map.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            var e = it.next();
            if (nowNs - expiryExtractor.applyAsLong(e.getValue()) >= 0L) {
                it.remove();
            }
        }
        nonEmpty = !map.isEmpty();
    }
}
