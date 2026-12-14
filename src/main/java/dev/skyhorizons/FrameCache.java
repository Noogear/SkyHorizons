package dev.skyhorizons;

import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;

final class FrameCache {
    record Key(ChunkSource source, long pos) {}
    private static final class Entry {
        final CompletableFuture<ChunkFrame> ready;
        final int weight;
        long expires;
        Entry(ChunkFrame frame, long expires) {
            ready = CompletableFuture.completedFuture(frame);
            weight = frame.weight();
            this.expires = expires;
        }
    }

    private final LinkedHashMap<Key, Entry> lru = new LinkedHashMap<>(128, .75f, true);
    private final long limit, ttl, cooldown;
    private long used;

    FrameCache(long limit, long ttl, long cooldown) {
        this.limit = limit;
        this.ttl = ttl;
        this.cooldown = cooldown;
    }

    synchronized CompletableFuture<ChunkFrame> get(Key key, long now) {
        Entry entry = lru.get(key);
        if (entry == null) return null;
        if (now - entry.expires < 0) return entry.ready;
        remove(key);
        return null;
    }

    synchronized void dirty(Key key, long now) {
        Entry entry = lru.get(key);
        if (entry != null && entry.expires - now > cooldown) entry.expires = now + cooldown;
    }

    synchronized void remove(Key key) {
        Entry old = lru.remove(key);
        if (old != null) used -= old.weight;
    }

    synchronized void put(Key key, ChunkFrame frame, long now) {
        remove(key);
        if (frame.weight() > limit) return;
        used += frame.weight();
        lru.put(key, new Entry(frame, now + ttl));
        while (used > limit) used -= lru.pollFirstEntry().getValue().weight;
    }

    synchronized void clear(ChunkSource source) {
        lru.entrySet().removeIf(e -> {
            if (e.getKey().source != source) return false;
            used -= e.getValue().weight;
            return true;
        });
    }
}
