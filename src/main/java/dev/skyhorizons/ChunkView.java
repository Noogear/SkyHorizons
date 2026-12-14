package dev.skyhorizons;

import it.unimi.dsi.fastutil.longs.*;

import java.util.concurrent.CompletableFuture;

// Region threads publish changes under the monitor. Only the EventLoop touches delivery state.
final class ChunkView {
    private final LongSet nativeChunks = new LongOpenHashSet();
    final Long2LongOpenHashMap sent = new Long2LongOpenHashMap();
    final Long2ObjectLinkedOpenHashMap<CompletableFuture<ChunkFrame>> queue = new Long2ObjectLinkedOpenHashMap<>();
    final LongLinkedOpenHashSet refresh = new LongLinkedOpenHashSet();

    private final Long2LongOpenHashMap due = new Long2LongOpenHashMap();
    private final Long2BooleanOpenHashMap presence = new Long2BooleanOpenHashMap();
    private long next;
    int x, z, radius = -1, inner;

    int distance(long pos) {
        return Math.max(Math.abs((int) pos - x), Math.abs((int) (pos >> 32) - z));
    }

    synchronized void move(int x, int z, int radius, int inner) {
        this.x = x;
        this.z = z;
        this.radius = radius;
        this.inner = inner;
        due.keySet().removeIf((long p) -> distance(p) > radius);
        presence.keySet().removeIf((long p) -> distance(p) > radius);
        queue.keySet().removeIf((long p) -> distance(p) > radius || distance(p) <= inner);
        refresh.removeIf((long p) -> distance(p) > radius);
    }

    synchronized void reset(boolean dimension) {
        if (dimension) nativeChunks.clear();
        radius = -1;
        sent.clear();
        queue.clear();
        refresh.clear();
        due.clear();
        presence.clear();
    }

    boolean missing(long pos) {
        return !nativeChunks.contains(pos) && !sent.containsKey(pos) && !queue.containsKey(pos) && !refresh.contains(pos);
    }

    boolean delivered(long pos, long fingerprint) {
        return sent.containsKey(pos) && sent.get(pos) == fingerprint;
    }

    synchronized void nativeChunk(long pos) {
        nativeChunks.add(pos);
        due.remove(pos);
        presence.remove(pos);
        refresh.remove(pos);
        sent.remove(pos);
        queue.remove(pos);
    }

    synchronized boolean forget(long pos) {
        boolean nativeChunk = nativeChunks.remove(pos);
        if (distance(pos) > radius) return false;
        if (!nativeChunk) return sent.containsKey(pos);
        due.remove(pos);
        presence.remove(pos);
        sent.put(pos, ChunkFrame.NATIVE);
        return true;
    }

    synchronized void calibrate(long pos, boolean present) {
        if (distance(pos) <= radius) presence.put(pos, present);
    }

    synchronized void schedule(long pos, long when) {
        if (distance(pos) > radius) return;
        if (due.isEmpty() || when - next < 0) next = when;
        if (!due.containsKey(pos) || when - due.get(pos) < 0) due.put(pos, when);
    }

    synchronized void collect(long now) {
        if (!presence.isEmpty()) {
            for (var it = presence.long2BooleanEntrySet().fastIterator(); it.hasNext();) {
                var e = it.next();
                long pos = e.getLongKey();
                // Loading or unloading alone must not invalidate a retained native packet.
                boolean mismatch = sent.containsKey(pos) && sent.get(pos) != ChunkFrame.NATIVE
                    && (sent.get(pos) == ChunkFrame.AIR) == e.getBooleanValue();
                if (queue.remove(pos) != null || mismatch) refresh.add(pos);
            }
            presence.clear();
        }
        if (due.isEmpty() || now - next < 0) return;
        long delay = Long.MAX_VALUE;
        for (var it = due.long2LongEntrySet().fastIterator(); it.hasNext();) {
            var e = it.next();
            long pos = e.getLongKey();
            long remaining = e.getLongValue() - now;
            if (remaining > 0) {
                delay = Math.min(delay, remaining);
                continue;
            }
            if (!nativeChunks.contains(pos) && (distance(pos) > inner || sent.containsKey(pos))) {
                queue.remove(pos);
                refresh.add(pos);
            }
            it.remove();
        }
        next = now + delay;
    }
}
