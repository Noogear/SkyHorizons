package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;

// Zero-boxing striped primitive FrameCache: 16-way StampedLock optimistic-read buckets + Clock-LRU eviction.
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

    static final class SourceTable {
        final Object sourceKey;
        final Stripe[] stripes = new Stripe[STRIPES];

        SourceTable(Object sourceKey) {
            this.sourceKey = sourceKey;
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

    SourceTable register(ChunkSource source) {
        Object sk = sourceKey(source);
        return bySource.computeIfAbsent(sk, SourceTable::new);
    }

    private static Node readStripe(Stripe stripe, long pos) {
        long stamp = stripe.lock.tryOptimisticRead();
        if (stamp != 0L) {
            Node node;
            try {
                node = stripe.map.get(pos);
            } catch (RuntimeException concurrentRehash) {
                stamp = 0L;
                node = null;
            }
            if (stamp != 0L && stripe.lock.validate(stamp)) {
                return node;
            }
        }
        stamp = stripe.lock.readLock();
        try {
            return stripe.map.get(pos);
        } finally {
            stripe.lock.unlockRead(stamp);
        }
    }

    // Fast-path hot read using direct SourceTable handle (zero ConcurrentHashMap lookup, zero CAS on uncontended reads).
    CompletableFuture<ChunkFrame> getDirect(SourceTable table, long pos, long now) {
        return lookup(table, pos, now, true);
    }

    // Double-check lookup inside synchronized miss path without double-counting misses.
    CompletableFuture<ChunkFrame> peekDirect(SourceTable table, long pos, long now) {
        return lookup(table, pos, now, false);
    }

    private CompletableFuture<ChunkFrame> lookup(SourceTable table, long pos, long now, boolean countMiss) {
        if (table == null) {
            if (countMiss) misses.increment();
            return null;
        }
        Node node = readStripe(table.stripe(pos), pos);
        if (node == null) {
            if (countMiss) misses.increment();
            return null;
        }
        if (now - node.expires < 0) {
            if (!node.accessed) node.accessed = true;
            hits.increment();
            return node.ready;
        }
        removeNode(table, pos, node);
        if (countMiss) misses.increment();
        return null;
    }

    CompletableFuture<ChunkFrame> get(ChunkSource source, long pos, long now) {
        return lookup(bySource.get(sourceKey(source)), pos, now, true);
    }

    CompletableFuture<ChunkFrame> get(Key key, long now) {
        return get(key.source(), key.pos(), now);
    }

    // Aligns entry expiry with an authoritative refresh deadline, never extending past TTL.
    void expireAtDirect(SourceTable table, long pos, long deadline) {
        if (table == null) return;
        Stripe stripe = table.stripe(pos);
        synchronized (lruLock) {
            Node node = readStripe(stripe, pos);
            if (node != null) {
                node.expires = (deadline - node.ttlExpires < 0) ? deadline : node.ttlExpires;
                node.accessed = false;
                moveToTail(node);
            }
        }
    }

    void expireAt(ChunkSource source, long pos, long deadline) {
        expireAtDirect(bySource.get(sourceKey(source)), pos, deadline);
    }

    void expireAt(Key key, long deadline) {
        expireAt(key.source(), key.pos(), deadline);
    }

    void removeDirect(SourceTable table, long pos) {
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

    void remove(ChunkSource source, long pos) {
        removeDirect(bySource.get(sourceKey(source)), pos);
    }

    private void removeNode(SourceTable table, long pos, Node expected) {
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

    void putDirect(SourceTable table, long pos, ChunkFrame frame, long now) {
        putDirect(table, pos, frame, now, Long.MIN_VALUE);
    }

    void putDirect(SourceTable table, long pos, ChunkFrame frame, long now, long deadline) {
        int weight = frame.weight();
        Object sk = table.sourceKey;
        synchronized (lruLock) {
            if (weight > limit) {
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
                return;
            }
            Node node = new Node(sk, pos, frame, now + ttl);
            if (deadline != Long.MIN_VALUE && deadline - node.ttlExpires < 0) {
                node.expires = deadline;
            }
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

    void put(ChunkSource source, long pos, ChunkFrame frame, long now) {
        int weight = frame.weight();
        Object sk = sourceKey(source);
        if (weight > limit) {
            removeDirect(bySource.get(sk), pos);
            return;
        }
        SourceTable table = bySource.computeIfAbsent(sk, SourceTable::new);
        putDirect(table, pos, frame, now);
    }

    void put(Key key, ChunkFrame frame, long now) {
        put(key.source(), key.pos(), frame, now);
    }

    // Clears all entries for a world while keeping its SourceTable intact for live ChunkSource handles.
    void clear(ChunkSource source) {
        clearDirect(bySource.get(sourceKey(source)));
    }

    void clearDirect(SourceTable table) {
        if (table == null) return;
        synchronized (lruLock) {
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

    void unregister(ChunkSource source) {
        Object sk = sourceKey(source);
        synchronized (lruLock) {
            var table = bySource.remove(sk);
            if (table != null) clearDirect(table);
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
