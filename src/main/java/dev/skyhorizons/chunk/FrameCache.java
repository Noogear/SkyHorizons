package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;

// Intrusive O(1) global LRU backed by per-world primitive Long2ObjectOpenHashMap (zero Key/Long boxing).
public final class FrameCache {
    record Key(ChunkSource source, long pos) {}

    private static final class Node {
        final ChunkSource source;
        final long pos;
        final CompletableFuture<ChunkFrame> ready;
        final int weight;
        final long ttlExpires;
        long expires;
        Node prev, next;

        Node(ChunkSource source, long pos, ChunkFrame frame, long ttlExpires) {
            this.source = source;
            this.pos = pos;
            this.ready = CompletableFuture.completedFuture(frame);
            this.weight = frame.weight();
            this.ttlExpires = ttlExpires;
            this.expires = ttlExpires;
        }
    }

    private final IdentityHashMap<ChunkSource, Long2ObjectOpenHashMap<Node>> bySource = new IdentityHashMap<>(4);
    private Node head; // least-recently-used
    private Node tail; // most-recently-used
    private int count;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final long limit, ttl;
    private long used;

    public FrameCache(long limit, long ttl) {
        this.limit = limit;
        this.ttl = ttl;
    }

    synchronized CompletableFuture<ChunkFrame> get(ChunkSource source, long pos, long now) {
        var map = bySource.get(source);
        if (map == null) {
            misses.increment();
            return null;
        }
        Node node = map.get(pos);
        if (node == null) {
            misses.increment();
            return null;
        }
        if (now - node.expires < 0) {
            moveToTail(node);
            hits.increment();
            return node.ready;
        }
        map.remove(pos);
        unlink(node);
        used -= node.weight;
        count--;
        misses.increment();
        return null;
    }

    CompletableFuture<ChunkFrame> get(Key key, long now) {
        return get(key.source(), key.pos(), now);
    }

    // Aligns entry expiry with an authoritative refresh deadline, never extending past TTL.
    synchronized void expireAt(ChunkSource source, long pos, long deadline) {
        var map = bySource.get(source);
        if (map == null) return;
        Node node = map.get(pos);
        if (node != null) {
            node.expires = (deadline - node.ttlExpires < 0) ? deadline : node.ttlExpires;
            moveToTail(node);
        }
    }

    void expireAt(Key key, long deadline) {
        expireAt(key.source(), key.pos(), deadline);
    }

    synchronized void remove(ChunkSource source, long pos) {
        var map = bySource.get(source);
        if (map == null) return;
        Node old = map.remove(pos);
        if (old != null) {
            unlink(old);
            used -= old.weight;
            count--;
        }
    }

    void remove(Key key) {
        remove(key.source(), key.pos());
    }

    synchronized void put(ChunkSource source, long pos, ChunkFrame frame, long now) {
        int weight = frame.weight();
        var map = bySource.get(source);
        if (weight > limit) {
            if (map != null) {
                Node old = map.remove(pos);
                if (old != null) {
                    unlink(old);
                    used -= old.weight;
                    count--;
                }
            }
            return;
        }
        if (map == null) {
            map = new Long2ObjectOpenHashMap<>(256);
            bySource.put(source, map);
        }
        Node node = new Node(source, pos, frame, now + ttl);
        Node old = map.put(pos, node);
        if (old != null) {
            unlink(old);
            used -= old.weight;
            count--;
        }
        linkTail(node);
        used += weight;
        count++;
        while (used > limit && head != null) {
            Node oldest = head;
            unlink(oldest);
            var oldestMap = oldest.source == source ? map : bySource.get(oldest.source);
            if (oldestMap != null) oldestMap.remove(oldest.pos);
            used -= oldest.weight;
            count--;
        }
    }

    void put(Key key, ChunkFrame frame, long now) {
        put(key.source(), key.pos(), frame, now);
    }

    synchronized void clear(ChunkSource source) {
        var map = bySource.remove(source);
        if (map == null) return;
        for (Node node : map.values()) {
            unlink(node);
            used -= node.weight;
            count--;
        }
    }

    private void linkTail(Node node) {
        node.prev = tail;
        node.next = null;
        if (tail != null) tail.next = node;
        else head = node;
        tail = node;
    }

    private void unlink(Node node) {
        Node p = node.prev;
        Node n = node.next;
        if (p != null) p.next = n;
        else head = n;
        if (n != null) n.prev = p;
        else tail = p;
        node.prev = null;
        node.next = null;
    }

    private void moveToTail(Node node) {
        if (node == tail) return;
        unlink(node);
        linkTail(node);
    }

    public synchronized long usedBytes() { return used; }
    public long limitBytes() { return limit; }
    public synchronized int size() { return count; }
    public long hits() { return hits.sum(); }
    public long misses() { return misses.sum(); }
}
