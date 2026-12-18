package dev.skyhorizons.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;

import java.util.function.Supplier;

/**
 * Bounded primitive-long LRU map with O(1) touch and oldest-entry eviction.
 * Not thread-safe; callers guard externally via their owning monitor.
 */
public final class BoundedLongLruMap<V> {
    private final Long2ObjectLinkedOpenHashMap<V> map;
    private final int maxEntries;

    public BoundedLongLruMap(int maxEntries) {
        this(16, maxEntries);
    }

    public BoundedLongLruMap(int initialCapacity, int maxEntries) {
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be positive: " + maxEntries);
        this.map = new Long2ObjectLinkedOpenHashMap<>(initialCapacity, 0.75f);
        this.maxEntries = maxEntries;
    }

    /** Looks up {@code key} without updating LRU order. */
    public V peek(long key) {
        return map.get(key);
    }

    /** Looks up {@code key} and promotes it to most-recently-used if present. */
    public V touch(long key) {
        return map.getAndMoveToLast(key);
    }

    /** Returns the existing entry (promoted to MRU) or creates, inserts, and enforces {@code maxEntries}. */
    public V getOrCreate(long key, Supplier<V> factory) {
        V value = map.getAndMoveToLast(key);
        if (value == null) {
            value = factory.get();
            map.put(key, value);
            if (map.size() > maxEntries) {
                map.removeFirst();
            }
        }
        return value;
    }

    public V remove(long key) {
        return map.remove(key);
    }

    public void clear() {
        map.clear();
    }

    public int size() {
        return map.size();
    }
}
