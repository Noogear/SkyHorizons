package dev.skyhorizons.chunk;

import io.netty.util.internal.PlatformDependent;

import java.util.Collection;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

// Single-thread async coordinator owning lock-free MPSC event ingestion and periodic off-main-thread delta flushing.
public final class HorizonCoordinator {
    private static final long IDLE_PARK_NS = 500_000_000L;

    private final Queue<Runnable> queue = PlatformDependent.newMpscQueue();
    private final AtomicBoolean parked = new AtomicBoolean(false);
    private final Supplier<Collection<ChunkSource>> worlds;
    private final Logger logger;
    private final Thread thread;
    private volatile long deltaIntervalNs;
    private volatile boolean stopped;

    public HorizonCoordinator(Supplier<Collection<ChunkSource>> worlds, long deltaIntervalNs, Logger logger) {
        this.worlds = worlds;
        this.deltaIntervalNs = Math.max(0L, deltaIntervalNs);
        this.logger = logger;
        this.thread = Thread.ofPlatform().daemon().name("SkyHorizons-coordinator").start(this::loop);
    }

    public void setDeltaIntervalNs(long intervalNs) {
        this.deltaIntervalNs = Math.max(0L, intervalNs);
        wake();
    }

    // Lock-free O(1) submission from any thread (main, region, Netty, or worker).
    public void submit(Runnable task) {
        if (stopped || task == null) return;
        queue.offer(task);
        if (parked.get() && parked.compareAndSet(true, false)) {
            LockSupport.unpark(thread);
        }
    }

    public void wake() {
        if (parked.get() && parked.compareAndSet(true, false)) {
            LockSupport.unpark(thread);
        }
    }

    public void close() {
        stopped = true;
        LockSupport.unpark(thread);
        try {
            thread.join(2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void loop() {
        long nextFlush = System.nanoTime() + effectiveInterval();
        while (!stopped) {
            drainQueue();
            long interval = deltaIntervalNs;
            long now = System.nanoTime();
            if (interval > 0L) {
                if (now - nextFlush >= 0L) {
                    nextFlush = now + interval;
                    flushWorlds();
                    drainQueue();
                }
            }
            if (stopped || !queue.isEmpty()) continue;
            long parkNs = interval > 0L ? Math.max(1_000_000L, nextFlush - System.nanoTime()) : IDLE_PARK_NS;
            parked.set(true);
            if (!stopped && queue.isEmpty()) {
                LockSupport.parkNanos(parkNs);
            }
            parked.set(false);
        }
        drainQueue();
    }

    private long effectiveInterval() {
        long interval = deltaIntervalNs;
        return interval > 0L ? interval : IDLE_PARK_NS;
    }

    private void drainQueue() {
        Runnable task;
        int processed = 0;
        while ((task = queue.poll()) != null) {
            try {
                task.run();
            } catch (Throwable t) {
                logger.log(Level.WARNING, "Coordinator task failed", t);
            }
            if (++processed >= 4096 && stopped) break;
        }
    }

    private void flushWorlds() {
        for (var source : worlds.get()) {
            if (stopped) return;
            try {
                source.flushDeltas();
            } catch (Throwable t) {
                logger.log(Level.WARNING, "Delta flush failed for " + source.level.dimension().identifier(), t);
            }
        }
    }
}
