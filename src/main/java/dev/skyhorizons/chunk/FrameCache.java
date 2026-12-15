package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;

// Zero-boxing striped primitive FrameCache: 16-way StampedLock read-parallel buckets + Clock-LRU eviction.
public final class FrameCache {
    record Key(ChunkSource source, long pos) {}

    private static final Object NULL_SOURCE = new Object();
    private static final int STRIPES = 16;
    private static final int STRIPE_MASK = STRIPES - 1;

    private static final class Node {
        final Object sourceKey;
        final long pos;
        final CompletableFuture<ChunkFrame> ready;
        final int weight;
        final long ttlExpires;
        volatile long expires;
        volatile boolean accessed;
        Node prev, next;

        Node(Object sourceKey, long pos, ChunkFrame frame, long ttlExpires) {
            this.sourceKey = sourceKey;
            this.pos = pos;
            this.ready = CompletableFuture.completedFuture(frame);
            this.weight = frame.weight();
            this.ttlExpires = ttlExpires;
            this.expires = ttlExpires;
        }
    }

    private static final class Stripe {
        final StampedLock lock = new StampedLock();
        final Long2ObjectOpenHashMap<Node> map = new Long2ObjectOpenHashMap<>(32);
    }

    private static final class SourceTable {
        final Stripe[] stripes = new Stripe[STRIPES];

        SourceTable() {
            for (int i = 0; i < STRIPES; i++) stripes[i] = new Stripe();
        }

        Stripe stripe(long pos) {
            return stripes[(int) (HashCommon.mix(pos) & STRIPE_MASK)];
        }
    }

    private final ConcurrentHashMap<Object, SourceTable> bySource = new ConcurrentHashMap<>(8);
    private final Object lruLock = new Object();
    private Node head; // eviction candidate (least-recently-used)
    private Node tail; // most-recently-used
    private volatile int count;
    private volatile long used;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final long limit, ttl;

    public FrameCache(long limit, long ttl) {
        this.limit = limit;
        this.ttl = ttl;
    }

    private static Object sourceKey(ChunkSource source) {
        return source == null ? NULL_SOURCE : source;
    }

    CompletableFuture<ChunkFrame> get(ChunkSource source, long pos, long now) {
        var table = bySource.get(sourceKey(source));
        if (table == null) {
            misses.increment();
            return null;
        }
        Stripe stripe = table.stripe(pos);
        Node node;
        long stamp = stripe.lock.readLock();
        try {
            node = stripe.map.get(pos);
        } finally {
            stripe.lock.unlockRead(stamp);
        }
        if (node == null) {
            misses.increment();
            return null;
        }
        if (now - node.expires < 0) {
            if (!node.accessed) node.accessed = true;
            hits.increment();
            return node.ready;
        }
        removeNode(sourceKey(source), pos, node);
        misses.increment();
        return null;
    }

    CompletableFuture<ChunkFrame> get(Key key, long now) {
        return get(key.source(), key.pos(), now);
    }

    // Aligns entry expiry with an authoritative refresh deadline, never extending past TTL.
    void expireAt(ChunkSource source, long pos, long deadline) {
        var table = bySource.get(sourceKey(source));
        if (table == null) return;
        Stripe stripe = table.stripe(pos);
        synchronized (lruLock) {
            Node node;
            long stamp = stripe.lock.readLock();
            try {
                node = stripe.map.get(pos);
            } finally {
                stripe.lock.unlockRead(stamp);
            }
            if (node != null) {
                node.expires = (deadline - node.ttlExpires < 0) ? deadline : node.ttlExpires;
                node.accessed = false;
                moveToTail(node);
            }
        }
    }

    void expireAt(Key key, long deadline) {
        expireAt(key.source(), key.pos(), deadline);
    }

    void remove(ChunkSource source, long pos) {
        Object sk = sourceKey(source);
        var table = bySource.get(sk);
        if (table == null) return;
        Stripe stripe = table.stripe(pos);
        synchronized (lruLock) {
            Node old;
            long stamp = stripe.lock.writeLock();
            try {
                old = stripe.map.remove(pos);
            } finally {
                stripe.lock.unlockWrite(stamp);
            }
            if (old != null) {
                unlink(old);
                used -= old.weight;
                count--;
            }
        }
    }

    private void removeNode(Object sk, long pos, Node expected) {
        var table = bySource.get(sk);
        if (table == null) return;
        Stripe stripe = table.stripe(pos);
        synchronized (lruLock) {
            boolean removed = false;
            long stamp = stripe.lock.writeLock();
            try {
                if (stripe.map.get(pos) == expected) {
                    stripe.map.remove(pos);
                    removed = true;
                }
            } finally {
                stripe.lock.unlockWrite(stamp);
            }
            if (removed) {
                unlink(expected);
                used -= expected.weight;
                count--;
            }
        }
    }

    void remove(Key key) {
        remove(key.source(), key.pos());
    }

    void put(ChunkSource source, long pos, ChunkFrame frame, long now) {
        int weight = frame.weight();
        Object sk = sourceKey(source);
        synchronized (lruLock) {
            var table = bySource.get(sk);
            if (weight > limit) {
                if (table != null) {
                    Stripe stripe = table.stripe(pos);
                    Node old;
                    long stamp = stripe.lock.writeLock();
                    try {
                        old = stripe.map.remove(pos);
                    } finally {
                        stripe.lock.unlockWrite(stamp);
                    }
                    if (old != null) {
                        unlink(old);
                        used -= old.weight;
                        count--;
                    }
                }
                return;
            }
            if (table == null) {
                table = new SourceTable();
                bySource.put(sk, table);
            }
            Node node = new Node(sk, pos, frame, now + ttl);
            Stripe stripe = table.stripe(pos);
            Node old;
            long stamp = stripe.lock.writeLock();
            try {
                old = stripe.map.put(pos, node);
            } finally {
                stripe.lock.unlockWrite(stamp);
            }
            if (old != null) {
                unlink(old);
                used -= old.weight;
                count--;
            }
            linkTail(node);
            used += weight;
            count++;
            evictOverLimit(sk, table);
        }
    }

    void put(Key key, ChunkFrame frame, long now) {
        put(key.source(), key.pos(), frame, now);
    }

    void clear(ChunkSource source) {
        Object sk = sourceKey(source);
        synchronized (lruLock) {
            var table = bySource.remove(sk);
            if (table == null) return;
            for (Stripe stripe : table.stripes) {
                long stamp = stripe.lock.writeLock();
                try {
                    for (Node node : stripe.map.values()) {
                        unlink(node);
                        used -= node.weight;
                        count--;
                    }
                    stripe.map.clear();
                } finally {
                    stripe.lock.unlockWrite(stamp);
                }
            }
        }
    }

    private void evictOverLimit(Object currentSk, SourceTable currentTable) {
        int scanned = 0;
        int maxSecondChance = Math.max(1, count);
        while (used > limit && head != null) {
            Node candidate = head;
            if (candidate.accessed && scanned < maxSecondChance) {
                candidate.accessed = false;
                moveToTail(candidate);
                scanned++;
                continue;
            }
            unlink(candidate);
            var targetTable = candidate.sourceKey == currentSk ? currentTable : bySource.get(candidate.sourceKey);
            if (targetTable != null) {
                Stripe stripe = targetTable.stripe(candidate.pos);
                long stamp = stripe.lock.writeLock();
                try {
                    if (stripe.map.get(candidate.pos) == candidate) stripe.map.remove(candidate.pos);
                } finally {
                    stripe.lock.unlockWrite(stamp);
                }
            }
            used -= candidate.weight;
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

    public long usedBytes() { return used; }
    public long limitBytes() { return limit; }
    public int size() { return count; }
    public long hits() { return hits.sum(); }
    public long misses() { return misses.sum(); }
}
