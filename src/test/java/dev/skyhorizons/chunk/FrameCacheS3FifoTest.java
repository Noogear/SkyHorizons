package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;

import static org.junit.jupiter.api.Assertions.*;

class FrameCacheS3FifoTest {

    // Exact baseline copy of the previous 1-bit Clock-LRU + fixed-TTL FrameCache for apples-to-apples A/B testing.
    private static final class LegacyClockLruCache {
        private static final int STRIPES = 16;
        private static final int STRIPE_MASK = STRIPES - 1;

        private static final class Node {
            final long pos;
            final CompletableFuture<ChunkFrame> ready;
            final int weight;
            final long ttlExpires;
            volatile long expires;
            volatile boolean accessed;
            Node prev, next;

            Node(long pos, ChunkFrame frame, long ttlExpires) {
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

        private final Stripe[] stripes = new Stripe[STRIPES];
        private final Object lruLock = new Object();
        private Node head, tail;
        private int count;
        private long used;
        private final long limit, ttl;
        private final LongAdder hits = new LongAdder();

        LegacyClockLruCache(long limit, long ttl) {
            this.limit = limit;
            this.ttl = ttl;
            for (int i = 0; i < STRIPES; i++) stripes[i] = new Stripe();
        }

        private Stripe stripe(long pos) {
            return stripes[(int) (HashCommon.mix(pos) & STRIPE_MASK)];
        }

        private static Node readStripe(Stripe s, long pos) {
            long stamp = s.lock.tryOptimisticRead();
            if (stamp != 0L) {
                Node n;
                try {
                    n = s.map.get(pos);
                } catch (RuntimeException e) {
                    stamp = 0L;
                    n = null;
                }
                if (stamp != 0L && s.lock.validate(stamp)) return n;
            }
            stamp = s.lock.readLock();
            try {
                return s.map.get(pos);
            } finally {
                s.lock.unlockRead(stamp);
            }
        }

        CompletableFuture<ChunkFrame> get(long pos, long now) {
            Node n = readStripe(stripe(pos), pos);
            if (n == null) return null;
            if (now - n.expires < 0) {
                if (!n.accessed) n.accessed = true;
                hits.increment();
                return n.ready;
            }
            Stripe s = stripe(pos);
            synchronized (lruLock) {
                long st = s.lock.writeLock();
                boolean removed = false;
                try {
                    if (s.map.get(pos) == n) {
                        s.map.remove(pos);
                        removed = true;
                    }
                } finally {
                    s.lock.unlockWrite(st);
                }
                if (removed) {
                    unlink(n);
                    used -= n.weight;
                    count--;
                }
            }
            return null;
        }

        void put(long pos, ChunkFrame frame, long now) {
            int w = frame.weight();
            synchronized (lruLock) {
                Node n = new Node(pos, frame, now + ttl);
                Stripe s = stripe(pos);
                Node old;
                long st = s.lock.writeLock();
                try {
                    old = s.map.put(pos, n);
                } finally {
                    s.lock.unlockWrite(st);
                }
                if (old != null) {
                    unlink(old);
                    used -= old.weight;
                    count--;
                }
                linkTail(n);
                used += w;
                count++;
                int scanned = 0;
                int maxSecondChance = Math.max(1, count);
                while (used > limit && head != null) {
                    Node c = head;
                    if (c.accessed && scanned < maxSecondChance) {
                        c.accessed = false;
                        moveToTail(c);
                        scanned++;
                        continue;
                    }
                    unlink(c);
                    Stripe cs = stripe(c.pos);
                    long cst = cs.lock.writeLock();
                    try {
                        if (cs.map.get(c.pos) == c) cs.map.remove(c.pos);
                    } finally {
                        cs.lock.unlockWrite(cst);
                    }
                    used -= c.weight;
                    count--;
                }
            }
        }

        private void linkTail(Node n) {
            n.prev = tail;
            n.next = null;
            if (tail != null) tail.next = n;
            else head = n;
            tail = n;
        }

        private void unlink(Node n) {
            Node p = n.prev, nx = n.next;
            if (p != null) p.next = nx;
            else head = nx;
            if (nx != null) nx.prev = p;
            else tail = p;
            n.prev = n.next = null;
        }

        private void moveToTail(Node n) {
            if (n == tail) return;
            unlink(n);
            linkTail(n);
        }
    }

    @Test
    void lazyHalfTtlSlidesUpToHardCapAndNeverExtendsPinnedDeadline() {
        long sec = 1_000_000_000L;
        long ttl = 1200 * sec; // 20 min
        var frame = new ChunkFrame(null, 64, 0, new byte[64], 1L, true);
        var cache = new FrameCache(64L << 20, ttl);
        var table = cache.register(null);

        // 1. Clean hot chunk slides across 1x, 2x, 3x TTL, then expires at 4x TTL hard ceiling
        long cleanPos = 101L;
        cache.putDirect(table, cleanPos, frame, 0L);
        assertNotNull(cache.getDirect(table, cleanPos, 900 * sec));   // past half-TTL -> slides
        assertNotNull(cache.getDirect(table, cleanPos, 1800 * sec));  // past 1.5x TTL -> still alive & slides
        assertNotNull(cache.getDirect(table, cleanPos, 2800 * sec));  // past 2.3x TTL -> still alive & slides
        assertNotNull(cache.getDirect(table, cleanPos, 3800 * sec));  // past 3.1x TTL -> capped at 4x TTL (4800s)
        assertNotNull(cache.getDirect(table, cleanPos, 4799 * sec));  // 1s before hard ceiling
        assertNull(cache.getDirect(table, cleanPos, 4800 * sec));     // expired at 4x TTL hard ceiling

        // 2. Pinned (dirty/unsaved) chunk NEVER slides past its authoritative deadline
        long dirtyPos = 202L;
        cache.putDirect(table, dirtyPos, frame, 0L, 15 * sec);
        assertNotNull(cache.getDirect(table, dirtyPos, 10 * sec));    // past half of 15s, but pinned!
        assertNotNull(cache.getDirect(table, dirtyPos, 14 * sec));
        assertNull(cache.getDirect(table, dirtyPos, 15 * sec));
    }

    @Test
    void deterministicJitterSpreadsBurstExpirationsSmoothly() {
        long sec = 1_000_000_000L;
        long ttl = 1200 * sec;
        var frame = new ChunkFrame(null, 64, 0, new byte[64], 2L, true);
        var cache = new FrameCache(64L << 20, ttl);
        var table = cache.register(null);

        int n = 800;
        for (int i = 0; i < n; i++) {
            cache.putDirect(table, i, frame, 0L);
        }
        // Without jitter, all 800 expire at t=1200s. With ±12.5% jitter, ~half expire before 1200s and ~half after.
        int aliveAt1200 = 0;
        for (int i = 0; i < n; i++) {
            if (cache.getDirect(table, i, ttl) != null) aliveAt1200++;
        }
        assertTrue(aliveAt1200 > 250 && aliveAt1200 < 550,
            "Expected jitter to split expirations around 1200s, aliveAt1200=" + aliveAt1200);
    }

    @Test
    void benchmarkHotHubPlusElytraScanAndAvalancheAndConcurrency() throws Exception {
        long sec = 1_000_000_000L;
        long ttl = 1200 * sec;
        var frame = new ChunkFrame(null, 1024, 0, new byte[1024], 7L, true);
        int capacitySlots = 2000;
        long limitBytes = (long) capacitySlots * frame.weight();

        // === Scenario A: Hot Hub (1000 chunks) + Elytra One-Shot Scan Flood (16000 cold chunks) ===
        var legacyA = new LegacyClockLruCache(limitBytes, ttl);
        var s3A = new FrameCache(limitBytes, ttl);
        var s3TableA = s3A.register(null);

        // Warm 1000 hot hub chunks + 1 extra hit so they prove hotness
        for (int i = 0; i < 1000; i++) {
            legacyA.put(i, frame, 0L);
            legacyA.get(i, 1L);
            s3A.putDirect(s3TableA, i, frame, 0L);
            s3A.getDirect(s3TableA, i, 1L);
        }

        // Interleave 16 rounds of: 1000 one-shot elytra cold chunks + 500 hot hub lookups (realistic hub + flyers)
        int legacyHubHits = 0, s3HubHits = 0, totalHubQueries = 0;
        long tLegacyStart = System.nanoTime();
        long coldId = 100_000L;
        for (int round = 0; round < 16; round++) {
            long now = (round + 1) * 5L * sec;
            for (int c = 0; c < 1000; c++) {
                legacyA.put(coldId++, frame, now);
            }
            for (int h = 0; h < 500; h++) {
                int pos = (round * 250 + h) % 1000;
                totalHubQueries++;
                if (legacyA.get(pos, now) != null) legacyHubHits++;
                else legacyA.put(pos, frame, now);
            }
        }
        double legacyMs = (System.nanoTime() - tLegacyStart) / 1e6;

        long tS3Start = System.nanoTime();
        coldId = 100_000L;
        for (int round = 0; round < 16; round++) {
            long now = (round + 1) * 5L * sec;
            for (int c = 0; c < 1000; c++) {
                s3A.putDirect(s3TableA, coldId++, frame, now);
            }
            for (int h = 0; h < 500; h++) {
                int pos = (round * 250 + h) % 1000;
                if (s3A.getDirect(s3TableA, pos, now) != null) s3HubHits++;
                else s3A.putDirect(s3TableA, pos, frame, now);
            }
        }
        double s3Ms = (System.nanoTime() - tS3Start) / 1e6;

        double legacyHitPct = 100.0 * legacyHubHits / totalHubQueries;
        double s3HitPct = 100.0 * s3HubHits / totalHubQueries;
        System.out.printf("BENCH_A_SCAN_FLOOD legacy_hub_hit=%.1f%% (%.2fms) | s3fifo_hub_hit=%.1f%% (%.2fms)%n",
            legacyHitPct, legacyMs, s3HitPct, s3Ms);
        assertTrue(s3HitPct > legacyHitPct + 20.0,
            "S3-FIFO should strongly outperform 1-bit Clock-LRU under scan flood: " + s3HitPct + " vs " + legacyHitPct);

        // === Scenario B: 60-minute Hot Hub TTL Avalanche (800 chunks loaded together at t=0) ===
        var legacyB = new LegacyClockLruCache(64L << 20, ttl);
        var s3B = new FrameCache(64L << 20, ttl);
        var s3TableB = s3B.register(null);
        for (int i = 0; i < 800; i++) {
            legacyB.put(i, frame, 0L);
            s3B.putDirect(s3TableB, i, frame, 0L);
        }
        int legacyMisses = 0, s3Misses = 0;
        int legacyPeakSpike = 0, s3PeakSpike = 0;
        // Sample every 60s for 60 minutes (3x TTL)
        for (int min = 1; min <= 60; min++) {
            long now = min * 60L * sec;
            int lStepMiss = 0, sStepMiss = 0;
            for (int i = 0; i < 800; i++) {
                if (legacyB.get(i, now) == null) {
                    lStepMiss++;
                    legacyB.put(i, frame, now);
                }
                if (s3B.getDirect(s3TableB, i, now) == null) {
                    sStepMiss++;
                    s3B.putDirect(s3TableB, i, frame, now);
                }
            }
            legacyMisses += lStepMiss;
            s3Misses += sStepMiss;
            legacyPeakSpike = Math.max(legacyPeakSpike, lStepMiss);
            s3PeakSpike = Math.max(s3PeakSpike, sStepMiss);
        }
        System.out.printf("BENCH_B_TTL_60M legacy_misses=%d (peak=%d) | s3fifo_misses=%d (peak=%d)%n",
            legacyMisses, legacyPeakSpike, s3Misses, s3PeakSpike);
        assertEquals(0, s3Misses, "Active clean hot hub should have 0 TTL misses over 60 minutes (within 4x TTL)");
        assertTrue(legacyMisses >= 1600, "Legacy fixed TTL should expire all 800 chunks multiple times");

        // === Scenario C: 8-Thread Concurrent Hot Read Throughput (zero cache-line ping-pong check) ===
        int threads = 8;
        int opsPerThread = 250_000;
        var legacyC = new LegacyClockLruCache(64L << 20, ttl);
        var s3C = new FrameCache(64L << 20, ttl);
        var s3TableC = s3C.register(null);
        for (int i = 0; i < 1024; i++) {
            legacyC.put(i, frame, 0L);
            s3C.putDirect(s3TableC, i, frame, 0L);
        }
        // Warmup
        for (int i = 0; i < 50_000; i++) {
            legacyC.get(i & 1023, 1000L);
            s3C.getDirect(s3TableC, i & 1023, 1000L);
        }
        double legacyMops = measure8T(() -> {
            long sum = 0;
            for (int i = 0; i < opsPerThread; i++) {
                if (legacyC.get(i & 1023, 1000L) != null) sum++;
            }
            assertEquals(opsPerThread, sum);
        }, threads, opsPerThread);
        double s3Mops = measure8T(() -> {
            long sum = 0;
            for (int i = 0; i < opsPerThread; i++) {
                if (s3C.getDirect(s3TableC, i & 1023, 1000L) != null) sum++;
            }
            assertEquals(opsPerThread, sum);
        }, threads, opsPerThread);
        System.out.printf("BENCH_C_8T_READ legacy=%.2f Mops/s | s3fifo=%.2f Mops/s%n", legacyMops, s3Mops);
    }

    private static double measure8T(Runnable worker, int threads, int opsPerThread) throws Exception {
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            pool.execute(() -> {
                try {
                    start.await();
                    worker.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        long t0 = System.nanoTime();
        start.countDown();
        done.await();
        long elapsed = System.nanoTime() - t0;
        pool.shutdownNow();
        return (threads * (double) opsPerThread) / (elapsed / 1e3);
    }
}
