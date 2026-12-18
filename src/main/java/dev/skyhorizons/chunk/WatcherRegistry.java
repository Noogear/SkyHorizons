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

    private final Object lock = new Object();
    private final ObjectOpenHashSet<Watcher> watchers = new ObjectOpenHashSet<>();
    private volatile Watcher[] snapshot = EMPTY;

    public void add(Watcher watcher) {
        if (watcher == null) return;
        synchronized (lock) {
            if (watchers.add(watcher)) {
                snapshot = watchers.toArray(EMPTY);
            }
        }
    }

    public void remove(Watcher watcher) {
        if (watcher == null) return;
        synchronized (lock) {
            if (watchers.remove(watcher)) {
                snapshot = watchers.isEmpty() ? EMPTY : watchers.toArray(EMPTY);
            }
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

    public void clear() {
        synchronized (lock) {
            watchers.clear();
            snapshot = EMPTY;
        }
    }
}
