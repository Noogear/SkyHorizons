package dev.skyhorizons.core;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;

/**
 * Bounded, overflow-safe primitive {@code long -> expiryNs} cooldown map with zero boxing.
 * Replaces ad-hoc {@code Long2LongOpenHashMap} deduplication tables across chunk and synth layers.
 * Not thread-safe; callers must guard externally (e.g. via owning service monitor).
 */
public final class LongCooldownMap {
    private final Long2LongOpenHashMap expiries;
    private final int maxEntries;
    private final long pruneIntervalNs;
    private long lastPruneNs = Long.MIN_VALUE;

    public LongCooldownMap(int initialCapacity, int maxEntries, long pruneIntervalNs) {
        this.expiries = new Long2LongOpenHashMap(initialCapacity);
        this.expiries.defaultReturnValue(Long.MIN_VALUE);
        this.maxEntries = maxEntries;
        this.pruneIntervalNs = pruneIntervalNs;
    }

    /**
     * Attempts to acquire the cooldown slot for {@code key}.
     *
     * @return {@code true} if {@code key} was absent or expired (and is now armed until {@code nowNs + windowNs});
     *         {@code false} if {@code key} is still within its active cooldown window.
     */
    public boolean tryAcquire(long key, long nowNs, long windowNs) {
        if (lastPruneNs == Long.MIN_VALUE) {
            lastPruneNs = nowNs;
        } else if (nowNs - lastPruneNs >= pruneIntervalNs) {
            pruneExpired(nowNs);
            lastPruneNs = nowNs;
        }

        long existingExp = expiries.get(key);
        if (existingExp != Long.MIN_VALUE && nowNs - existingExp < 0L) {
            return false;
        }

        if (expiries.size() >= maxEntries) {
            pruneExpired(nowNs);
            lastPruneNs = nowNs;
            if (expiries.size() >= maxEntries) {
                expiries.clear();
            }
        }
        expiries.put(key, nowNs + windowNs);
        return true;
    }

    public void clear() {
        expiries.clear();
        lastPruneNs = Long.MIN_VALUE;
    }

    public int size() {
        return expiries.size();
    }

    private void pruneExpired(long nowNs) {
        var it = expiries.long2LongEntrySet().fastIterator();
        while (it.hasNext()) {
            if (nowNs - it.next().getLongValue() >= 0L) {
                it.remove();
            }
        }
    }
}
