package dev.skyhorizons.chunk;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.core.ChunkKeys;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;

/**
 * Zero-boxing 16-way striped S3-FIFO + Clock frame cache with optimistic reads and jittered TTL.
 */
public final class FrameCache {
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
        final long ttlExpires, maxExpires;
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
            this.ttlExpires = this.expires = ttlExpires;
            this.maxExpires = maxExpires;
        }
    }

    private static final class NodeQueue {
        Node head, tail;

        void linkTail(Node node) {
            node.prev = tail;
            node.next = null;
            if (tail != null) tail.next = node;
            else head = node;
            tail = node;
        }

        void unlink(Node node) {
            Node p = node.prev, n = node.next;
            if (p != null) p.next = n; else head = n;
            if (n != null) n.prev = p; else tail = p;
            node.prev = node.next = null;
        }

        void moveToTail(Node node) {
            if (node == tail) return;
            unlink(node);
            linkTail(node);
        }
    }

    private static final class Stripe {
        final StampedLock lock = new StampedLock();
        final Long2ObjectOpenHashMap<Node> map = new Long2ObjectOpenHashMap<>(32);

        Node read(long pos) {
            long stamp = lock.tryOptimisticRead();
            if (stamp != 0L) {
                Node node;
                try {
                    node = map.get(pos);
                } catch (RuntimeException concurrentRehash) {
                    stamp = 0L;
                    node = null;
                }
                if (stamp != 0L && lock.validate(stamp)) return node;
            }
            stamp = lock.readLock();
            try {
                return map.get(pos);
            } finally {
                lock.unlockRead(stamp);
            }
        }

        Node put(long pos, Node node) {
            long stamp = lock.writeLock();
            try { return map.put(pos, node); } finally { lock.unlockWrite(stamp); }
        }

        Node remove(long pos) {
            long stamp = lock.writeLock();
            try { return map.remove(pos); } finally { lock.unlockWrite(stamp); }
        }

        boolean removeIfSame(long pos, Node expected) {
            long stamp = lock.writeLock();
            try {
                if (map.get(pos) != expected) return false;
                map.remove(pos);
                return true;
            } finally {
                lock.unlockWrite(stamp);
            }
        }
    }

    public static final class SourceTable {
        final Object sourceKey;
        final Stripe[] stripes = new Stripe[STRIPES];

        SourceTable(Object sourceKey) {
            this.sourceKey = sourceKey;
            for (int i = 0; i < STRIPES; i++) stripes[i] = new Stripe();
        }

        Stripe stripe(long pos) { return stripes[(int) (ChunkKeys.mix64(pos) & STRIPE_MASK)]; }
        Stripe stripeFromMix(long mix) { return stripes[(int) (mix & STRIPE_MASK)]; }
    }

    private final ConcurrentHashMap<Object, SourceTable> bySource = new ConcurrentHashMap<>(8);
    private final Object lruLock = new Object();
    private final NodeQueue small = new NodeQueue();
    private final NodeQueue main = new NodeQueue();
    private long smallUsed;
    private volatile int count;
    private volatile long used;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final long limit, smallLimit, ttl, halfTtl, maxTtlSpan, jitterStep;

    public FrameCache(long limit, long ttl) {
        this.limit = limit;
        this.smallLimit = limit / 10;
        this.ttl = ttl;
        this.halfTtl = ttl >>> 1;
        this.maxTtlSpan = ttl <= Long.MAX_VALUE / 4 ? ttl * 4 : ttl;
        this.jitterStep = ttl >> 10;
    }

    private long jitteredTtl(long mix) {
        return jitterStep == 0L ? ttl : ttl + ((mix & 0xFFL) - 128L) * jitterStep;
    }

    private static Object sourceKey(Object source) { return source == null ? NULL_SOURCE : source; }

    public SourceTable register(Object source) {
        return bySource.computeIfAbsent(sourceKey(source), SourceTable::new);
    }

    public CompletableFuture<ChunkFrame> getDirect(SourceTable table, long pos, long now) {
        return lookup(table, pos, now, true);
    }

    public CompletableFuture<ChunkFrame> peekDirect(SourceTable table, long pos, long now) {
        return lookup(table, pos, now, false);
    }

    public CompletableFuture<ChunkFrame> get(Object source, long pos, long now) {
        return lookup(bySource.get(sourceKey(source)), pos, now, true);
    }

    private CompletableFuture<ChunkFrame> lookup(SourceTable table, long pos, long now, boolean countMiss) {
        if (table == null) {
            if (countMiss) misses.increment();
            return null;
        }
        Stripe stripe = table.stripe(pos);
        Node node = stripe.read(pos);
        if (node == null) {
            if (countMiss) misses.increment();
            return null;
        }
        long exp = node.expires;
        long remaining = exp - now;
        if (remaining > 0) {
            int f = node.freq;
            if (f < MAX_FREQ) node.freq = (byte) (f + 1);
            if (remaining < halfTtl && !node.pinnedExpiry) {
                long cap = node.maxExpires;
                if (exp != cap) {
                    long nextExp = now + ttl;
                    NODE_EXPIRES.compareAndSet(node, exp, (nextExp - cap < 0) ? nextExp : cap);
                }
            }
            hits.increment();
            return node.ready;
        }
        synchronized (lruLock) {
            if (stripe.removeIfSame(pos, node)) detach(node);
        }
        if (countMiss) misses.increment();
        return null;
    }

    public void expireAtDirect(SourceTable table, long pos, long deadline) {
        if (table == null) return;
        Stripe stripe = table.stripe(pos);
        synchronized (lruLock) {
            Node node = stripe.read(pos);
            if (node != null) {
                node.pinnedExpiry = true;
                node.expires = (deadline - node.ttlExpires < 0) ? deadline : node.ttlExpires;
                node.freq = 0;
                (node.inMain ? main : small).moveToTail(node);
            }
        }
    }

    public void removeDirect(SourceTable table, long pos) {
        if (table == null) return;
        synchronized (lruLock) {
            Node old = table.stripe(pos).remove(pos);
            if (old != null) detach(old);
        }
    }

    public void putDirect(SourceTable table, long pos, ChunkFrame frame, long now) {
        putDirect(table, pos, frame, now, Long.MIN_VALUE);
    }

    public void putDirect(SourceTable table, long pos, ChunkFrame frame, long now, long deadline) {
        int weight = frame.weight();
        Object sk = table.sourceKey;
        synchronized (lruLock) {
            if (weight > limit) {
                Node old = table.stripe(pos).remove(pos);
                if (old != null) detach(old);
                return;
            }
            long mix = ChunkKeys.mix64(pos);
            Node node = new Node(sk, pos, frame, now + jitteredTtl(mix), now + maxTtlSpan);
            if (deadline != Long.MIN_VALUE) {
                node.pinnedExpiry = true;
                if (deadline - node.ttlExpires < 0) node.expires = deadline;
            }
            Node old = table.stripeFromMix(mix).put(pos, node);
            if (old != null) detach(old);
            small.linkTail(node);
            smallUsed += weight;
            used += weight;
            count++;
            evictOverLimit(sk, table, now);
        }
    }

    public void put(Object source, long pos, ChunkFrame frame, long now) {
        if (frame.weight() > limit) {
            SourceTable table = bySource.get(sourceKey(source));
            if (table != null) removeDirect(table, pos);
            return;
        }
        putDirect(register(source), pos, frame, now);
    }

    public void clearDirect(SourceTable table) {
        if (table == null) return;
        synchronized (lruLock) {
            for (Stripe stripe : table.stripes) {
                long stamp = stripe.lock.writeLock();
                try {
                    for (Node node : stripe.map.values()) detach(node);
                    stripe.map.clear();
                } finally {
                    stripe.lock.unlockWrite(stamp);
                }
            }
        }
    }

    public void unregister(Object source) {
        synchronized (lruLock) {
            SourceTable table = bySource.remove(sourceKey(source));
            if (table != null) clearDirect(table);
        }
    }

    private void evictOverLimit(Object currentSk, SourceTable currentTable, long now) {
        int mainScans = 0;
        int maxMainScans = Math.max(1, count) * (MAX_FREQ + 1);
        while (used > limit) {
            if (small.head != null && (smallUsed > smallLimit || main.head == null)) {
                Node c = small.head;
                if (smallLimit > 0L && c.freq > 0 && now - c.expires < 0) {
                    small.unlink(c);
                    smallUsed -= c.weight;
                    c.freq = 0;
                    c.inMain = true;
                    main.linkTail(c);
                    continue;
                }
                evictNode(c, currentSk, currentTable);
            } else if (main.head != null) {
                Node c = main.head;
                int f = c.freq;
                if (f > 0 && mainScans < maxMainScans && now - c.expires < 0) {
                    c.freq = (byte) (f - 1);
                    main.moveToTail(c);
                    mainScans++;
                    continue;
                }
                evictNode(c, currentSk, currentTable);
            } else {
                break;
            }
        }
    }

    private void evictNode(Node c, Object currentSk, SourceTable currentTable) {
        detach(c);
        SourceTable target = c.sourceKey == currentSk ? currentTable : bySource.get(c.sourceKey);
        if (target != null) target.stripe(c.pos).removeIfSame(c.pos, c);
    }

    private void detach(Node node) {
        if (node.inMain) main.unlink(node);
        else { small.unlink(node); smallUsed -= node.weight; }
        used -= node.weight;
        count--;
    }

    public long usedBytes() { return used; }
    public long limitBytes() { return limit; }
    public int size() { return count; }
    public long hits() { return hits.sum(); }
    public long misses() { return misses.sum(); }
}
