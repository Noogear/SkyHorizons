package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;

// Zero-boxing striped primitive FrameCache:
// - 16-way StampedLock optimistic-read buckets (zero CAS/allocation on hot hits)
// - S3-FIFO eviction (10% small FIFO absorbs one-shot flight scans; 90% main Clock protects hot hubs)
// - Deterministic TTL jitter (±12.5%) + lazy half-TTL sliding refresh (capped at 4x TTL, disabled on pinned deadlines)
public final class FrameCache {
    record Key(ChunkSource source, long pos) {}

    private static final Object NULL_SOURCE = new Object();
    private static final int STRIPES = 16;
    private static final int STRIPE_MASK = STRIPES - 1;
    private static final int MAX_FREQ = 3;
    private static final VarHandle NODE_EXPIRES;
    static {
        try {
            NODE_EXPIRES = MethodHandles.lookup().findVarHandle(Node.class, "expires", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final class Node {
        final Object sourceKey;
        final long pos;
        final CompletableFuture<ChunkFrame> ready;
        final int weight;
        final long ttlExpires;
        final long maxExpires;
        volatile long expires;
        volatile byte freq;
        volatile boolean pinnedExpiry;
        boolean inMain;
        Node prev, next;

        Node(Object sourceKey, long pos, ChunkFrame frame, long ttlExpires, long maxExpires) {
            this.sourceKey = sourceKey;
            this.pos = pos;
            this.ready = CompletableFuture.completedFuture(frame);
            this.weight = frame.weight();
            this.ttlExpires = ttlExpires;
            this.maxExpires = maxExpires;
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

        Stripe stripeFromMix(long mix) {
            return stripes[(int) (mix & STRIPE_MASK)];
        }
    }

    private final ConcurrentHashMap<Object, SourceTable> bySource = new ConcurrentHashMap<>(8);
    private final Object lruLock = new Object();
    // S3-FIFO queues (guarded by lruLock): small absorbs one-shot scans; main retains proven hot chunks.
    private Node smallHead;
    private Node smallTail;
    private long smallUsed;
    private Node mainHead;
    private Node mainTail;
    private volatile int count;
    private volatile long used;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final long limit;
    private final long smallLimit;
    private final long ttl;
    private final long halfTtl;
    private final long maxTtlSpan;
    private final long jitterStep;

    public FrameCache(long limit, long ttl) {
        this.limit = limit;
        this.smallLimit = limit / 10;
        this.ttl = ttl;
        this.halfTtl = ttl >>> 1;
        this.maxTtlSpan = ttl <= Long.MAX_VALUE / 4 ? ttl * 4 : ttl;
        this.jitterStep = ttl >> 10; // ttl / 1024; 0 for synthetic sub-1024ns tests
    }

    private long jitteredTtl(long mix) {
        return jitterStep == 0L ? ttl : ttl + ((mix & 0xFFL) - 128L) * jitterStep;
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
        long exp = node.expires;
        long remaining = exp - now;
        if (remaining > 0) {
            int f = node.freq;
            if (f < MAX_FREQ) node.freq = (byte) (f + 1);
            // Lazy half-TTL sliding refresh: checks register `remaining < halfTtl` first (0 extra field loads on 99.99% hits).
            if (remaining < halfTtl && !node.pinnedExpiry) {
                long cap = node.maxExpires;
                if (exp != cap) {
                    long nextExp = now + ttl;
                    long target = (nextExp - cap < 0) ? nextExp : cap;
                    NODE_EXPIRES.compareAndSet(node, exp, target);
                }
            }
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

    // Aligns entry expiry with an authoritative refresh deadline, never extending past initial TTL.
    void expireAtDirect(SourceTable table, long pos, long deadline) {
        if (table == null) return;
        Stripe stripe = table.stripe(pos);
        synchronized (lruLock) {
            Node node = readStripe(stripe, pos);
            if (node != null) {
                node.pinnedExpiry = true;
                node.expires = (deadline - node.ttlExpires < 0) ? deadline : node.ttlExpires;
                node.freq = 0;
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
                detach(old);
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
                detach(expected);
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
                    detach(old);
                }
                return;
            }
            long mix = HashCommon.mix(pos);
            Node node = new Node(sk, pos, frame, now + jitteredTtl(mix), now + maxTtlSpan);
            if (deadline != Long.MIN_VALUE) {
                node.pinnedExpiry = true;
                if (deadline - node.ttlExpires < 0) {
                    node.expires = deadline;
                }
            }
            Stripe stripe = table.stripeFromMix(mix);
            Node old;
            long stamp = stripe.lock.writeLock();
            try {
                old = stripe.map.put(pos, node);
            } finally {
                stripe.lock.unlockWrite(stamp);
            }
            if (old != null) {
                detach(old);
            }
            linkSmallTail(node);
            smallUsed += weight;
            used += weight;
            count++;
            evictOverLimit(sk, table, now);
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
                        detach(node);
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

    private void evictOverLimit(Object currentSk, SourceTable currentTable, long now) {
        int mainScans = 0;
        int maxMainScans = Math.max(1, count) * (MAX_FREQ + 1);
        while (used > limit) {
            if (smallHead != null && (smallUsed > smallLimit || mainHead == null)) {
                Node candidate = smallHead;
                if (smallLimit > 0L && candidate.freq > 0 && now - candidate.expires < 0) {
                    // Proven hot entry: promote from small FIFO to main Clock queue.
                    unlinkSmall(candidate);
                    smallUsed -= candidate.weight;
                    candidate.freq = 0;
                    candidate.inMain = true;
                    linkMainTail(candidate);
                    continue;
                }
                evictNode(candidate, currentSk, currentTable);
            } else if (mainHead != null) {
                Node candidate = mainHead;
                int f = candidate.freq;
                if (f > 0 && mainScans < maxMainScans && now - candidate.expires < 0) {
                    candidate.freq = (byte) (f - 1);
                    moveMainToTail(candidate);
                    mainScans++;
                    continue;
                }
                evictNode(candidate, currentSk, currentTable);
            } else {
                break;
            }
        }
    }

    private void evictNode(Node candidate, Object currentSk, SourceTable currentTable) {
        detach(candidate);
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
    }

    private void detach(Node node) {
        if (node.inMain) {
            unlinkMain(node);
        } else {
            unlinkSmall(node);
            smallUsed -= node.weight;
        }
        used -= node.weight;
        count--;
    }

    private void linkSmallTail(Node node) {
        node.prev = smallTail;
        node.next = null;
        if (smallTail != null) smallTail.next = node;
        else smallHead = node;
        smallTail = node;
    }

    private void unlinkSmall(Node node) {
        Node p = node.prev;
        Node n = node.next;
        if (p != null) p.next = n;
        else smallHead = n;
        if (n != null) n.prev = p;
        else smallTail = p;
        node.prev = null;
        node.next = null;
    }

    private void linkMainTail(Node node) {
        node.prev = mainTail;
        node.next = null;
        if (mainTail != null) mainTail.next = node;
        else mainHead = node;
        mainTail = node;
    }

    private void unlinkMain(Node node) {
        Node p = node.prev;
        Node n = node.next;
        if (p != null) p.next = n;
        else mainHead = n;
        if (n != null) n.prev = p;
        else mainTail = p;
        node.prev = null;
        node.next = null;
    }

    private void moveToTail(Node node) {
        if (node.inMain) moveMainToTail(node);
        else moveSmallToTail(node);
    }

    private void moveSmallToTail(Node node) {
        if (node == smallTail) return;
        unlinkSmall(node);
        linkSmallTail(node);
    }

    private void moveMainToTail(Node node) {
        if (node == mainTail) return;
        unlinkMain(node);
        linkMainTail(node);
    }

    public long usedBytes() { return used; }
    public long limitBytes() { return limit; }
    public int size() { return count; }
    public long hits() { return hits.sum(); }
    public long misses() { return misses.sum(); }
}
