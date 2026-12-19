package dev.skyhorizons.core;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;

/**
 * Bounded primitive {@code long -> long} LRU map with zero boxing and O(1) oldest-entry eviction.
 * Not thread-safe; callers guard externally via their owning monitor.
 */
public final class BoundedLong2LongLruMap {
    private final Long2LongLinkedOpenHashMap map;
    private final int maxEntries;

    public BoundedLong2LongLruMap(int maxEntries, long defaultReturnValue) {
        this(16, maxEntries, defaultReturnValue);
    }

    public BoundedLong2LongLruMap(int initialCapacity, int maxEntries, long defaultReturnValue) {
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be positive: " + maxEntries);
        this.map = new Long2LongLinkedOpenHashMap(initialCapacity, 0.75f);
        this.map.defaultReturnValue(defaultReturnValue);
        this.maxEntries = maxEntries;
    }

    /** Looks up {@code key} without updating LRU order; skips hashing when empty. */
    public long peek(long key) {
        return map.isEmpty() ? map.defaultReturnValue() : map.get(key);
    }

    public boolean isEmpty() {
        return map.isEmpty();
    }

    /** Looks up {@code key} and promotes it to most-recently-used if present. */
    public long touch(long key) {
        return map.getAndMoveToLast(key);
    }

    /** Inserts or updates {@code key} as most-recently-used, evicting the oldest entry if over capacity. */
    public void put(long key, long value) {
        map.putAndMoveToLast(key, value);
        if (map.size() > maxEntries) {
            map.removeFirstLong();
        }
    }

    public long remove(long key) {
        return map.remove(key);
    }

    public void clear() {
        map.clear();
    }

    public int size() {
        return map.size();
    }
}
