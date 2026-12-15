package dev.skyhorizons.chunk;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ConcurrencyBenchTest {
    @Test
    void benchmarkFrameCacheConcurrentReadThroughput() throws Exception {
        int entries = 2048;
        var frame = new ChunkFrame(null, 4096, -1, new byte[1024], 777L, true);
        var cache = new FrameCache(128L << 20, 600_000_000_000L);
        long now = System.nanoTime();
        for (int i = 0; i < entries; i++) {
            cache.put(null, i, frame, now);
        }

        int readers = 8;
        int opsPerThread = 200_000;
        ExecutorService pool = Executors.newFixedThreadPool(readers);
        try {
            // Warmup
            for (int i = 0; i < 50_000; i++) cache.get(null, i & (entries - 1), now + 100);

            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(readers);
            LongAdder hits = new LongAdder();
            for (int t = 0; t < readers; t++) {
                final int seed = t * 997;
                pool.execute(() -> {
                    try {
                        start.await();
                        long localHits = 0;
                        long ts = now + 1000;
                        for (int i = 0; i < opsPerThread; i++) {
                            if (cache.get(null, (seed + i) & (entries - 1), ts) != null) localHits++;
                        }
                        hits.add(localHits);
                    } catch (InterruptedException ignored) {
                    } finally {
                        done.countDown();
                    }
                });
            }
            long t0 = System.nanoTime();
            start.countDown();
            done.await();
            long elapsedNs = System.nanoTime() - t0;
            long totalOps = (long) readers * opsPerThread;
            double mops = totalOps / (elapsedNs / 1e3);
            System.out.printf("BENCH FrameCache 8T read: totalOps=%d elapsedMs=%.2f throughput=%.2f Mops/s%n",
                totalOps, elapsedNs / 1e6, mops);
            assertTrue(hits.sum() == totalOps);
        } finally {
            pool.shutdownNow();
        }
    }
}
