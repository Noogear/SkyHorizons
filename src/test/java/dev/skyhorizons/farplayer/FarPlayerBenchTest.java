package dev.skyhorizons.farplayer;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.assertTrue;

class FarPlayerBenchTest {
    @Test
    void benchmarkFarPlayerIndexConcurrentQueries() throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var index = new FarPlayerIndex(w -> 1000);
        UUID world = UUID.randomUUID();
        UUID viewer = UUID.randomUUID();
        // Populate 200 simulated online players across a 512x512 area
        for (int i = 0; i < 200; i++) {
            double x = ((i % 20) - 10) * 25.0;
            double z = ((i / 20) - 5) * 25.0;
            index.putSynthetic(UUID.randomUUID(), world, x, 64.0, z,
                0f, 0f, 0f, true, 1L, 1L, false);
        }

        int threads = 8;
        int opsPerThread = 25_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            // Warmup
            var wSnaps = new FarPlayerIndex.Snapshot[16];
            var wDists = new double[16];
            for (int i = 0; i < 5_000; i++) {
                index.nearestInto(world, viewer, 0.0, 0.0, 512.0, 16, id -> true, wSnaps, wDists);
            }

            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            LongAdder found = new LongAdder();
            for (int t = 0; t < threads; t++) {
                final double vx = (t - 4) * 10.0;
                pool.execute(() -> {
                    var snaps = new FarPlayerIndex.Snapshot[16];
                    var dists = new double[16];
                    try {
                        start.await();
                        long local = 0;
                        for (int i = 0; i < opsPerThread; i++) {
                            local += index.nearestInto(world, viewer, vx, 0.0, 512.0, 16, id -> true, snaps, dists);
                        }
                        found.add(local);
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
            long totalOps = (long) threads * opsPerThread;
            System.out.printf("BENCH FarPlayerIndex 8T query(200p): totalOps=%d elapsedMs=%.2f throughput=%.2f Mops/s found=%d%n",
                totalOps, elapsedNs / 1e6, totalOps / (elapsedNs / 1e3), found.sum());
            assertTrue(found.sum() > 0);
        } finally {
            pool.shutdownNow();
        }
    }
}
