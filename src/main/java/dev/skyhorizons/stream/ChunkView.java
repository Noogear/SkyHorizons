package dev.skyhorizons.stream;

import dev.skyhorizons.chunk.ChunkFrame;

import it.unimi.dsi.fastutil.longs.*;

import java.util.concurrent.CompletableFuture;

// Region threads publish changes under the monitor. Only the EventLoop touches delivery state.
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
    private final LongPredicate outsideRadius = p -> !inRadius(p);
    private final LongPredicate outsideOrInner = p -> !inRadius(p) || inInner(p);
    private long nextDue = Long.MAX_VALUE;
    volatile boolean woken;
    int x, z, radius = -1, inner;

    boolean inRadius(long pos) {
        return ChunkOrder.within((int) pos - x, (int) (pos >> 32) - z, radius);
    }

    boolean inInner(long pos) {
        return ChunkOrder.inNativeRange((int) pos - x, (int) (pos >> 32) - z, inner);
    }

    // True when this player is viewing pos as a horizon chunk (in horizon radius and not natively loaded).
    public synchronized boolean watchesHorizon(long pos) {
        return inRadius(pos) && !nativeChunks.contains(pos);
    }

    // True when the client already holds a horizon-delivered chunk frame (eligible for block deltas).
    public synchronized boolean hasDeliveredHorizon(long pos) {
        if (!inRadius(pos) || nativeChunks.contains(pos)) return false;
        long fp = sent.get(pos);
        return fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE;
    }

    public synchronized void move(int x, int z, int radius, int inner) {
        this.x = x;
        this.z = z;
        this.radius = radius;
        this.inner = inner;
        if (!due.isEmpty()) due.keySet().removeIf(outsideRadius);
        if (!presence.isEmpty()) presence.keySet().removeIf(outsideRadius);
        if (!queue.isEmpty()) queue.keySet().removeIf(outsideOrInner);
        if (!refresh.isEmpty()) refresh.removeIf(outsideRadius);
        if (due.isEmpty()) nextDue = Long.MAX_VALUE;
        woken = true;
    }

    synchronized void reset(boolean dimension) {
        if (dimension) nativeChunks.clear();
        radius = -1;
        sent.clear();
        exactSent.clear();
        queue.clear();
        refresh.clear();
        due.clear();
        presence.clear();
        nextDue = Long.MAX_VALUE;
        woken = true;
    }

    public boolean missing(long pos) {
        return !nativeChunks.contains(pos) && !sent.containsKey(pos) && !queue.containsKey(pos) && !refresh.contains(pos);
    }

    boolean delivered(long pos, long fingerprint) {
        return sent.get(pos) == fingerprint;
    }

    public synchronized void markSent(long pos, long fingerprint, boolean exact) {
        sent.put(pos, fingerprint);
        if (exact) exactSent.add(pos);
        else exactSent.remove(pos);
    }

    synchronized void removeSent(long pos) {
        exactSent.remove(pos);
    }

    // Handles an outbound native chunk packet: detects resends (island reset/refresh)
    // and suppresses redundant upgrades when the client already holds an exact, unmodified horizon chunk.
    synchronized int onNativeChunk(long pos) {
        boolean replaced = !nativeChunks.add(pos);
        boolean suppress = !replaced && exactSent.contains(pos) && !due.containsKey(pos) && !refresh.contains(pos);
        due.remove(pos);
        presence.remove(pos);
        refresh.remove(pos);
        sent.remove(pos);
        exactSent.remove(pos);
        queue.remove(pos);
        if (replaced) return NATIVE_REPLACED;
        return suppress ? NATIVE_SUPPRESSED : NATIVE_FORWARD;
    }

    synchronized boolean nativeChunk(long pos) {
        return onNativeChunk(pos) == NATIVE_REPLACED;
    }

    synchronized boolean forget(long pos) {
        boolean nativeChunk = nativeChunks.remove(pos);
        if (!inRadius(pos)) return false;
        if (!nativeChunk) return sent.containsKey(pos);
        due.remove(pos);
        presence.remove(pos);
        sent.put(pos, ChunkFrame.NATIVE);
        exactSent.add(pos);
        return true;
    }

    public synchronized void calibrate(long pos, boolean present) {
        // Loading or unloading alone must not invalidate an exact retained chunk unless air/non-air state mismatched.
        long fp = sent.get(pos);
        if (fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE && (fp == ChunkFrame.AIR) == present) {
            exactSent.remove(pos);
        }
        if (inRadius(pos)) {
            presence.put(pos, present);
            woken = true;
        }
    }

    // Earliest-wins scheduling for immediate invalidations and retries.
    public synchronized void schedule(long pos, long when) {
        exactSent.remove(pos);
        if (!inRadius(pos)) return;
        if (due.isEmpty() || when - nextDue < 0) nextDue = when;
        long existing = due.get(pos);
        if (existing == Long.MIN_VALUE || when - existing < 0) due.put(pos, when);
        woken = true;
    }

    synchronized long nextDueNanos() {
        return due.isEmpty() ? Long.MAX_VALUE : nextDue;
    }

    synchronized boolean hasPendingEvents() {
        return !presence.isEmpty();
    }

    synchronized void collect(long now) {
        woken = false;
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
        if (due.isEmpty() || now - nextDue < 0) return;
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
}
