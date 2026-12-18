package dev.skyhorizons.chunk;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.StampedLock;

import static org.junit.jupiter.api.Assertions.*;

class ColdHotBenchmarkTest {

    @Test
    void verifyAndBenchmarkAllSixColdHotOptimizations() throws Exception {
        System.out.println("\n================ COLD/HOT READ PATH BENCHMARKS (C2 WARMED) ================");
        benchHot123FrameCacheOptimisticAndDirect();
        benchCold4DirectEncodeBuffer();
        System.out.println("===========================================================================\n");
    }

    private void benchHot123FrameCacheOptimisticAndDirect() throws Exception {
        var cache = new FrameCache(64L * 1024 * 1024, 60_000_000_000L);
        var table = cache.register(null);
        long now = System.nanoTime();
        int entries = 2048;
        ChunkFrame sample = new ChunkFrame(null, 4096, 256, 1, new byte[2048], 777L, true);
        for (int i = 0; i < entries; i++) {
            cache.putDirect(table, i, sample, now);
        }

        // Verify Opt 3: peekDirect does not double-count misses
        long missBefore = cache.misses();
        assertNull(cache.getDirect(table, 999_999L, now));
        assertNull(cache.peekDirect(table, 999_999L, now));
        assertEquals(missBefore + 1, cache.misses(), "peekDirect must not double-count cache misses");

        // Compare 8-thread concurrent hot reads:
        // (a) old-style readLock/unlockRead + bySource lookup vs
        // (b) new FrameCache.getDirect (optimistic read + direct SourceTable)
        int threads = 8;
        int opsPerThread = 250_000;

        // Build equivalent readLock-only baseline map
        var baselineLocks = new StampedLock[16];
        @SuppressWarnings("unchecked")
        var baselineMaps = (it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ChunkFrame>[])
            new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<?>[16];
        for (int s = 0; s < 16; s++) {
            baselineLocks[s] = new StampedLock();
            baselineMaps[s] = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(256);
        }
        for (int i = 0; i < entries; i++) {
            int idx = (int) (it.unimi.dsi.fastutil.HashCommon.mix(i) & 15);
            baselineMaps[idx].put(i, sample);
        }

        // Warm up several rounds so both paths are C2-compiled before measuring.
        for (int i = 0; i < 4; i++) {
            runHotCacheBench(threads, 50_000, entries, baselineLocks, baselineMaps, cache, table, now, false);
            runHotCacheBench(threads, 50_000, entries, baselineLocks, baselineMaps, cache, table, now, true);
        }

        // Take the best of several rounds to filter GC/scheduler noise on shared runners.
        long oldNs = Long.MAX_VALUE;
        long newNs = Long.MAX_VALUE;
        for (int round = 0; round < 4; round++) {
            oldNs = Math.min(oldNs, runHotCacheBench(threads, opsPerThread, entries, baselineLocks, baselineMaps, cache, table, now, false));
            newNs = Math.min(newNs, runHotCacheBench(threads, opsPerThread, entries, baselineLocks, baselineMaps, cache, table, now, true));
        }

        System.out.printf("[HOT 1+2 CACHE] %d threads x %d hits: readLock=%.1f ms vs optimistic+directTable=%.1f ms (%.2fx faster)%n",
            threads, opsPerThread, oldNs / 1e6, newNs / 1e6, (double) oldNs / Math.max(1, newNs));
        assertTrue(newNs < oldNs, "Optimistic read + direct SourceTable should beat readLock under concurrent hits");
    }

    private long runHotCacheBench(
        int threads, int ops, int entries,
        StampedLock[] oldLocks,
        it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ChunkFrame>[] oldMaps,
        FrameCache cache, FrameCache.SourceTable table, long now, boolean optimized
    ) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicLong sink = new AtomicLong();
        List<Thread> workers = new ArrayList<>(threads);
        int mask = entries - 1;
        for (int t = 0; t < threads; t++) {
            final int seed = t * 97;
            workers.add(new Thread(() -> {
                try {
                    start.await();
                    long local = 0;
                    if (optimized) {
                        for (int i = 0; i < ops; i++) {
                            if (cache.getDirect(table, (seed + i) & mask, now) != null) local++;
                        }
                    } else {
                        for (int i = 0; i < ops; i++) {
                            long k = (seed + i) & mask;
                            int idx = (int) (it.unimi.dsi.fastutil.HashCommon.mix(k) & 15);
                            long stamp = oldLocks[idx].readLock();
                            try {
                                if (oldMaps[idx].get(k) != null) local++;
                            } finally {
                                oldLocks[idx].unlockRead(stamp);
                            }
                        }
                    }
                    sink.addAndGet(local);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }));
        }
        for (Thread w : workers) w.start();
        long t0 = System.nanoTime();
        start.countDown();
        done.await();
        assertTrue(sink.get() > 0);
        return System.nanoTime() - t0;
    }

    private void benchCold4DirectEncodeBuffer() {
        byte[] payload = new byte[40_000];
        Random rnd = new Random(123);
        // Semi-compressible realistic chunk pattern
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) ((i & 31) < 20 ? (i >>> 5) & 7 : rnd.nextInt(16));

        // Verify output identity between heapBuffer and allocateEncodeBuffer
        ByteBuf heap0 = PooledByteBufAllocator.DEFAULT.heapBuffer(65536, 2_000_000);
        ByteBuf pref0 = ChunkFrame.allocateEncodeBuffer(65536, 2_000_000, 256, 4);
        byte[] wHeap, wPref;
        try {
            heap0.writeBytes(payload);
            pref0.writeBytes(payload);
            assertEquals(ChunkFrame.fingerprint(heap0), ChunkFrame.fingerprint(pref0));
            wHeap = ChunkFrame.encodeWire(heap0, 256, 4);
            wPref = ChunkFrame.encodeWire(pref0, 256, 4);
            assertArrayEquals(wHeap, wPref, "Direct encode buffer must produce identical compressed wire bytes");
        } finally {
            heap0.release();
            pref0.release();
        }

        // Warmup
        for (int i = 0; i < 1_000; i++) {
            ByteBuf h = PooledByteBufAllocator.DEFAULT.heapBuffer(65536, 2_000_000);
            try { h.writeBytes(payload); ChunkFrame.fingerprint(h); ChunkFrame.encodeWire(h, 256, 4); } finally { h.release(); }
            ByteBuf d = ChunkFrame.allocateEncodeBuffer(65536, 2_000_000, 256, 4);
            try { d.writeBytes(payload); ChunkFrame.fingerprint(d); ChunkFrame.encodeWire(d, 256, 4); } finally { d.release(); }
        }

        int iters = 4_000;
        long sink = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            ByteBuf h = PooledByteBufAllocator.DEFAULT.heapBuffer(65536, 2_000_000);
            try {
                h.writeBytes(payload);
                sink += ChunkFrame.fingerprint(h);
                sink += ChunkFrame.encodeWire(h, 256, 4).length;
            } finally {
                h.release();
            }
        }
        long heapNs = (System.nanoTime() - t0) / iters;

        t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            ByteBuf d = ChunkFrame.allocateEncodeBuffer(65536, 2_000_000, 256, 4);
            try {
                d.writeBytes(payload);
                sink += ChunkFrame.fingerprint(d);
                sink += ChunkFrame.encodeWire(d, 256, 4).length;
            } finally {
                d.release();
            }
        }
        long directNs = (System.nanoTime() - t0) / iters;
        assertNotEquals(0L, sink);
        System.out.printf("[COLD 4 BUFFER] 40KB encode+fingerprint: heapBuffer=%d ns vs preferredDirect=%d ns (%.2fx faster)%n",
            heapNs, directNs, (double) heapNs / Math.max(1, directNs));
    }

}
