package dev.skyhorizons.stream;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamConcurrencyBenchTest {
    @Test
    void benchmarkGlobalBudgetAndChunkOrderConcurrentThroughput() throws Exception {
        int threads = 8;
        int opsPerThread = 200_000;
        var budget = new HorizonPacer.Budget(1024L << 20); // 1 GiB/s
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            long base = System.nanoTime();
            // Warmup
            for (int i = 0; i < 50_000; i++) {
                budget.spend(64, base + i * 1000L);
                ChunkOrder.offsets(32, i % 9);
            }

            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            LongAdder ok = new LongAdder();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                pool.execute(() -> {
                    try {
                        start.await();
                        long localOk = 0;
                        long ts = base + 100_000_000L + tid * 1000L;
                        for (int i = 0; i < opsPerThread; i++) {
                            if (budget.spend(64, ts + (i & 1023) * 1000L)) localOk++;
                        }
                        ok.add(localOk);
                    } catch (InterruptedException ignored) {
                    } finally {
                        done.countDown();
                    }
                });
            }
            long t0 = System.nanoTime();
            start.countDown();
            done.await();
            long budgetNs = System.nanoTime() - t0;

            CountDownLatch start2 = new CountDownLatch(1);
            CountDownLatch done2 = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try {
                        start2.await();
                        int sum = 0;
                        for (int i = 0; i < opsPerThread; i++) {
                            sum += ChunkOrder.offsets(32, i % 9).length;
                        }
                        if (sum == 0) throw new AssertionError();
                    } catch (InterruptedException ignored) {
                    } finally {
                        done2.countDown();
                    }
                });
            }
            long t1 = System.nanoTime();
            start2.countDown();
            done2.await();
            long orderNs = System.nanoTime() - t1;

            long totalOps = (long) threads * opsPerThread;
            System.out.printf("BENCH Budget 8T spend: totalOps=%d elapsedMs=%.2f throughput=%.2f Mops/s ok=%d%n",
                totalOps, budgetNs / 1e6, totalOps / (budgetNs / 1e3), ok.sum());
            System.out.printf("BENCH ChunkOrder 8T offsets: totalOps=%d elapsedMs=%.2f throughput=%.2f Mops/s%n",
                totalOps, orderNs / 1e6, totalOps / (orderNs / 1e3));
            assertTrue(ok.sum() > 0);
        } finally {
            pool.shutdownNow();
        }
    }
}
