package dev.skyhorizons.stream;

import dev.skyhorizons.chunk.ChunkFrame;

import it.unimi.dsi.fastutil.longs.*;

import java.util.concurrent.CompletableFuture;

// Coordinator publishes changes under the monitor only after wait-free radius pre-filtering.
// Only the EventLoop touches delivery state; loadRadius = R, retainRadius = R + UNLOAD_MARGIN (1-chunk anti-jitter hysteresis).
public final class ChunkView {
    @FunctionalInterface
    public interface DeltaSink {
        void send(long chunkPos, java.util.List<?> packets);
    }

    public volatile DeltaSink deltaSink;
    static final int NATIVE_FORWARD = 0, NATIVE_REPLACED = 1, NATIVE_SUPPRESSED = 2;

    private final LongSet nativeChunks = new LongOpenHashSet();
    private final LongSet exactSent = new LongOpenHashSet();
    final Long2LongOpenHashMap sent = new Long2LongOpenHashMap();
    final Long2ObjectLinkedOpenHashMap<CompletableFuture<ChunkFrame>> queue = new Long2ObjectLinkedOpenHashMap<>();
    final LongLinkedOpenHashSet refresh = new LongLinkedOpenHashSet();

    private final Long2LongOpenHashMap due = new Long2LongOpenHashMap();
    {
        sent.defaultReturnValue(Long.MIN_VALUE);
        due.defaultReturnValue(Long.MIN_VALUE);
    }
    private final Long2BooleanOpenHashMap presence = new Long2BooleanOpenHashMap();
    private final LongPredicate outsideRetain = p -> !inRetainRadius(p);
    private final LongPredicate outsideLoadOrInner = p -> !inLoadRadius(p) || inInner(p);
    private long nextDue = Long.MAX_VALUE;
    private volatile boolean hasInbox;
    volatile boolean woken;
    volatile int x, z, radius = -1, retainRadius = -1;
    public int centerX() { return x; }
    public int centerZ() { return z; }
    int inner;

    boolean inLoadRadius(long pos) {
        int r = radius;
        return r >= 0 && ChunkOrder.within((int) pos - x, (int) (pos >> 32) - z, r);
    }

    boolean inRetainRadius(long pos) {
        int r = retainRadius;
        return r >= 0 && ChunkOrder.within((int) pos - x, (int) (pos >> 32) - z, r);
    }

    boolean inInner(long pos) {
        return ChunkOrder.inNativeRange((int) pos - x, (int) (pos >> 32) - z, inner);
    }

    // Wait-free radius pre-filter avoids acquiring monitor for out-of-range players.
    public boolean watchesHorizon(long pos) {
        if (!inRetainRadius(pos)) return false;
        synchronized (this) {
            return inRetainRadius(pos) && !nativeChunks.contains(pos);
        }
    }

    // Wait-free radius pre-filter before checking delivered horizon frame state.
    public boolean hasDeliveredHorizon(long pos) {
        if (!inRetainRadius(pos)) return false;
        synchronized (this) {
            if (!inRetainRadius(pos) || nativeChunks.contains(pos)) return false;
            long fp = sent.get(pos);
            return fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE;
        }
    }

    public boolean hasDeliveredRealHorizon(long pos) {
        if (!inRetainRadius(pos)) return false;
        synchronized (this) {
            if (!inRetainRadius(pos) || nativeChunks.contains(pos)) return false;
            long fp = sent.get(pos);
            return fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE && fp != ChunkFrame.SYNTHETIC;
        }
    }

    public synchronized void move(int x, int z, int radius, int inner) {
        this.x = x;
        this.z = z;
        this.radius = radius;
        this.retainRadius = radius < 0 ? -1 : radius + ChunkOrder.UNLOAD_MARGIN;
        this.inner = inner;
        if (hasInbox) {
            if (!due.isEmpty()) due.keySet().removeIf(outsideRetain);
            if (!presence.isEmpty()) presence.keySet().removeIf(outsideRetain);
            if (due.isEmpty()) nextDue = Long.MAX_VALUE;
            hasInbox = !due.isEmpty() || !presence.isEmpty();
        }
        if (!queue.isEmpty()) queue.keySet().removeIf(outsideLoadOrInner);
        if (!refresh.isEmpty()) refresh.removeIf(outsideRetain);
        woken = true;
    }

    synchronized void reset(boolean dimension) {
        if (dimension) nativeChunks.clear();
        radius = -1;
        retainRadius = -1;
        sent.clear();
        exactSent.clear();
        queue.clear();
        refresh.clear();
        if (hasInbox) {
            due.clear();
            presence.clear();
            nextDue = Long.MAX_VALUE;
            hasInbox = false;
        }
        woken = true;
    }

    // Fast EventLoop-only check: true when the client has received this chunk (horizon checked first for far-player hits).
    public boolean hasChunk(long pos) {
        return (!sent.isEmpty() && sent.containsKey(pos))
            || (!nativeChunks.isEmpty() && nativeChunks.contains(pos));
    }

    // Check sent first (hits for >90% of in-radius chunks) and short-circuit empty queue/refresh.
    public boolean missing(long pos) {
        return (sent.isEmpty() || !sent.containsKey(pos))
            && (nativeChunks.isEmpty() || !nativeChunks.contains(pos))
            && (queue.isEmpty() || !queue.containsKey(pos))
            && (refresh.isEmpty() || !refresh.contains(pos));
    }

    boolean delivered(long pos, long fingerprint) {
        return sent.get(pos) == fingerprint;
    }

    public synchronized void markSent(long pos, long fingerprint, boolean exact) {
        sent.put(pos, fingerprint);
        if (exact) exactSent.add(pos);
        else exactSent.remove(pos);
    }

    // Single-lock batch cleanup of exactSent flags for all chunks unloaded in a movement step.
    synchronized void removeExactSentBatch(LongArrayList removed) {
        if (exactSent.isEmpty()) return;
        for (int i = 0, n = removed.size(); i < n; i++) {
            exactSent.remove(removed.getLong(i));
        }
    }

    // Handles an outbound native chunk packet: detects resends (island reset/refresh)
    // and suppresses redundant upgrades when the client already holds an exact, unmodified horizon chunk.
    synchronized int onNativeChunk(long pos) {
        boolean replaced = !nativeChunks.add(pos);
        boolean wasExact = exactSent.remove(pos);
        boolean wasDue = hasInbox && due.remove(pos) != Long.MIN_VALUE;
        boolean wasRefresh = !refresh.isEmpty() && refresh.remove(pos);
        if (hasInbox) {
            presence.remove(pos);
            if (due.isEmpty()) nextDue = Long.MAX_VALUE;
            hasInbox = !due.isEmpty() || !presence.isEmpty();
        }
        sent.remove(pos);
        if (!queue.isEmpty()) queue.remove(pos);
        if (replaced) return NATIVE_REPLACED;
        return (wasExact && !wasDue && !wasRefresh) ? NATIVE_SUPPRESSED : NATIVE_FORWARD;
    }

    synchronized boolean nativeChunk(long pos) {
        return onNativeChunk(pos) == NATIVE_REPLACED;
    }

    synchronized boolean forget(long pos) {
        boolean nativeChunk = nativeChunks.remove(pos);
        if (!inRetainRadius(pos)) return false;
        if (!nativeChunk) return sent.containsKey(pos);
        if (hasInbox) {
            due.remove(pos);
            presence.remove(pos);
            if (due.isEmpty()) nextDue = Long.MAX_VALUE;
            hasInbox = !due.isEmpty() || !presence.isEmpty();
        }
        sent.put(pos, ChunkFrame.NATIVE);
        exactSent.add(pos);
        return true;
    }

    public void calibrate(long pos, boolean present) {
        if (!inRetainRadius(pos)) return;
        synchronized (this) {
            long fp = sent.get(pos);
            if (fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE && (fp == ChunkFrame.AIR) == present) {
                exactSent.remove(pos);
            }
            if (inRetainRadius(pos)) {
                presence.put(pos, present);
                hasInbox = true;
                woken = true;
            }
        }
    }

    // Earliest-wins scheduling for immediate invalidations and retries.
    public void schedule(long pos, long when) {
        if (!inRetainRadius(pos)) return;
        synchronized (this) {
            exactSent.remove(pos);
            if (!inRetainRadius(pos)) return;
            if (due.isEmpty() || when - nextDue < 0) nextDue = when;
            long existing = due.get(pos);
            if (existing == Long.MIN_VALUE || when - existing < 0) due.put(pos, when);
            hasInbox = true;
            woken = true;
        }
    }

    long nextDueNanos() {
        if (!hasInbox) return Long.MAX_VALUE;
        synchronized (this) {
            return due.isEmpty() ? Long.MAX_VALUE : nextDue;
        }
    }

    boolean hasPendingEvents() {
        if (!hasInbox) return false;
        synchronized (this) {
            return !presence.isEmpty();
        }
    }

    void collect(long now) {
        woken = false;
        if (!hasInbox) return;
        synchronized (this) {
            if (!presence.isEmpty()) {
                for (var it = presence.long2BooleanEntrySet().fastIterator(); it.hasNext();) {
                    var e = it.next();
                    long pos = e.getLongKey();
                    long fp = sent.get(pos);
                    boolean mismatch = fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE && (fp == ChunkFrame.AIR) == e.getBooleanValue();
                    if (queue.remove(pos) != null || mismatch) refresh.add(pos);
                }
                presence.clear();
            }
            if (!due.isEmpty() && now - nextDue >= 0) {
                long earliest = Long.MAX_VALUE;
                for (var it = due.long2LongEntrySet().fastIterator(); it.hasNext();) {
                    var e = it.next();
                    long pos = e.getLongKey();
                    if (e.getLongValue() - now > 0) {
                        if (e.getLongValue() - earliest < 0 || earliest == Long.MAX_VALUE) earliest = e.getLongValue();
                        continue;
                    }
                    if (!nativeChunks.contains(pos) && (!inInner(pos) || sent.containsKey(pos))) {
                        queue.remove(pos);
                        refresh.add(pos);
                    }
                    it.remove();
                }
                nextDue = due.isEmpty() ? Long.MAX_VALUE : earliest;
            }
            hasInbox = !due.isEmpty() || !presence.isEmpty();
        }
    }
}
