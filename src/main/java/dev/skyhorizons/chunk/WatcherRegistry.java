package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.network.protocol.Packet;

import java.util.List;

/**
 * Copy-on-write snapshot registry of active horizon chunk watchers.
 * Decouples L5 {@code chunk} from L6 {@code stream.ChunkView} via the {@link Watcher} contract.
 */
public final class WatcherRegistry {
    public interface Watcher {
        boolean watchesHorizon(long pos);
        void schedule(long pos, long deadline);
        void calibrate(long pos, boolean present);
        boolean hasDeliveredRealHorizon(long pos);
        void sendDeltas(long pos, List<Packet<?>> packets);
    }

    private static final Watcher[] EMPTY = new Watcher[0];

    private final ObjectOpenHashSet<Watcher> watchers = new ObjectOpenHashSet<>();
    private volatile Watcher[] snapshot = EMPTY;
    private boolean closed;

    public synchronized void add(Watcher watcher) {
        if (closed || watcher == null) return;
        if (watchers.add(watcher)) {
            snapshot = watchers.toArray(EMPTY);
        }
    }

    public synchronized void remove(Watcher watcher) {
        if (watcher == null) return;
        if (watchers.remove(watcher)) {
            snapshot = watchers.isEmpty() ? EMPTY : watchers.toArray(EMPTY);
        }
    }

    public Watcher[] snapshot() {
        return snapshot;
    }

    public boolean hasHorizonWatcher(long pos) {
        for (Watcher w : snapshot) {
            if (w.watchesHorizon(pos)) return true;
        }
        return false;
    }

    public void scheduleAll(long pos, long deadline) {
        for (Watcher w : snapshot) w.schedule(pos, deadline);
    }

    public void calibrateAll(long pos, boolean present) {
        for (Watcher w : snapshot) w.calibrate(pos, present);
    }

    public synchronized void clear() {
        watchers.clear();
        snapshot = EMPTY;
    }

    public synchronized void close() {
        closed = true;
        watchers.clear();
        snapshot = EMPTY;
    }
}
