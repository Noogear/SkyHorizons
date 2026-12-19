package dev.skyhorizons.stream;

import dev.skyhorizons.chunk.WatcherRegistry;
import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ChunkSpiral;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongPredicate;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.network.protocol.Packet;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Per-player chunk visibility & delivery state machine implementing {@link WatcherRegistry.Watcher}.
 * EventLoop owns delivery state; external threads publish invalidations via wait-free radius pre-filtering.
 */
public final class ChunkView implements WatcherRegistry.Watcher {
    @FunctionalInterface
    public interface DeltaSink {
        void send(long chunkPos, List<Packet<?>> packets);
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
    int inner;
    int queueEpoch;

    boolean inLoadRadius(long pos) {
        int r = radius;
        return r >= 0 && ChunkSpiral.within(ChunkKeys.x(pos) - x, ChunkKeys.z(pos) - z, r);
    }

    boolean inRetainRadius(long pos) {
        int r = retainRadius;
        return r >= 0 && ChunkSpiral.within(ChunkKeys.x(pos) - x, ChunkKeys.z(pos) - z, r);
    }

    boolean inInner(long pos) {
        return ChunkSpiral.inNativeRange(ChunkKeys.x(pos) - x, ChunkKeys.z(pos) - z, inner);
    }

    @Override
    public boolean watchesHorizon(long pos) {
        if (!inRetainRadius(pos)) return false;
        synchronized (this) {
            return inRetainRadius(pos) && !nativeChunks.contains(pos);
        }
    }

    public boolean hasDeliveredHorizon(long pos) {
        if (!inRetainRadius(pos)) return false;
        synchronized (this) {
            if (!inRetainRadius(pos) || nativeChunks.contains(pos)) return false;
            long fp = sent.get(pos);
            return fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE;
        }
    }

    @Override
    public boolean hasDeliveredRealHorizon(long pos) {
        if (!inRetainRadius(pos)) return false;
        synchronized (this) {
            if (!inRetainRadius(pos) || nativeChunks.contains(pos)) return false;
            long fp = sent.get(pos);
            return fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE && fp != ChunkFrame.SYNTHETIC && fp != ChunkFrame.SYNTHETIC_TEMPLATE;
        }
    }

    @Override
    public void sendDeltas(long pos, List<Packet<?>> packets) {
        DeltaSink sink = deltaSink;
        if (sink != null && hasDeliveredRealHorizon(pos)) {
            sink.send(pos, packets);
        }
    }

    public synchronized void move(int x, int z, int radius, int inner) {
        this.x = x;
        this.z = z;
        this.radius = radius;
        this.retainRadius = radius < 0 ? -1 : radius + ChunkSpiral.UNLOAD_MARGIN;
        this.inner = inner;
        if (hasInbox) {
            if (!due.isEmpty()) due.keySet().removeIf(outsideRetain);
            if (!presence.isEmpty()) presence.keySet().removeIf(outsideRetain);
            if (due.isEmpty()) nextDue = Long.MAX_VALUE;
            hasInbox = !due.isEmpty() || !presence.isEmpty();
        }
        if (!queue.isEmpty() && queue.keySet().removeIf(outsideLoadOrInner)) queueEpoch++;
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
        queueEpoch++;
        refresh.clear();
        if (hasInbox) {
            due.clear();
            presence.clear();
            nextDue = Long.MAX_VALUE;
            hasInbox = false;
        }
        woken = true;
    }

    public boolean hasChunk(long pos) {
        return (!sent.isEmpty() && sent.containsKey(pos))
            || (!nativeChunks.isEmpty() && nativeChunks.contains(pos));
    }

    public boolean missing(long pos) {
        return (sent.isEmpty() || !sent.containsKey(pos))
            && (nativeChunks.isEmpty() || !nativeChunks.contains(pos))
            && (queue.isEmpty() || !queue.containsKey(pos))
            && (refresh.isEmpty() || !refresh.contains(pos));
    }

    public synchronized void markSent(long pos, long fingerprint, boolean exact) {
        sent.put(pos, fingerprint);
        if (exact) exactSent.add(pos);
        else exactSent.remove(pos);
    }

    synchronized void pruneOutsideRetain(int cx, int cz, int retainRad, LongArrayList out) {
        if (sent.isEmpty()) return;
        for (var it = sent.keySet().iterator(); it.hasNext();) {
            long pos = it.nextLong();
            if (!ChunkSpiral.within(ChunkKeys.x(pos) - cx, ChunkKeys.z(pos) - cz, retainRad)) {
                out.add(pos);
                exactSent.remove(pos);
                it.remove();
            }
        }
    }

    synchronized boolean removeSent(long pos) {
        if (sent.remove(pos) == Long.MIN_VALUE) return false;
        exactSent.remove(pos);
        return true;
    }

    synchronized void drainAllSent(LongArrayList out) {
        if (sent.isEmpty()) return;
        for (var it = sent.keySet().iterator(); it.hasNext();) out.add(it.nextLong());
    }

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
        if (!queue.isEmpty() && queue.remove(pos) != null) queueEpoch++;
        if (replaced) return NATIVE_REPLACED;
        return (wasExact && !wasDue && !wasRefresh) ? NATIVE_SUPPRESSED : NATIVE_FORWARD;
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

    @Override
    public void calibrate(long pos, boolean present) {
        if (!inRetainRadius(pos)) return;
        synchronized (this) {
            if (!inRetainRadius(pos)) return;
            long fp = sent.get(pos);
            if (fp != Long.MIN_VALUE && fp != ChunkFrame.NATIVE && (fp == ChunkFrame.AIR) == present) {
                exactSent.remove(pos);
            }
            presence.put(pos, present);
            hasInbox = true;
            woken = true;
        }
    }

    @Override
    public void schedule(long pos, long when) {
        if (!inRetainRadius(pos)) return;
        synchronized (this) {
            if (!inRetainRadius(pos)) return;
            exactSent.remove(pos);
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
                    boolean removed = queue.remove(pos) != null;
                    if (removed) queueEpoch++;
                    if (removed || mismatch) refresh.add(pos);
                }
                presence.clear();
            }
            if (!due.isEmpty() && now - nextDue >= 0) {
                long earliest = Long.MAX_VALUE;
                for (var it = due.long2LongEntrySet().fastIterator(); it.hasNext();) {
                    var e = it.next();
                    long pos = e.getLongKey(), dueAt = e.getLongValue();
                    if (dueAt - now > 0) {
                        if (earliest == Long.MAX_VALUE || dueAt - earliest < 0) earliest = dueAt;
                        continue;
                    }
                    if (!nativeChunks.contains(pos) && (!inInner(pos) || sent.containsKey(pos))) {
                        if (queue.remove(pos) != null) queueEpoch++;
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
