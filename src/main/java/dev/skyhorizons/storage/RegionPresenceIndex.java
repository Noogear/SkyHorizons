package dev.skyhorizons.storage;

import dev.skyhorizons.core.BoundedLongLruMap;
import dev.skyhorizons.core.ChunkKeys;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.function.LongConsumer;

/**
 * Bounded, concurrency-capped asynchronous region presence index with zero NMS dependencies.
 * <ul>
 *   <li>Anvil ({@code .mca}): reads the 4 KiB sector table into a 1024-chunk bitmap; corrupt/truncated
 *       headers fall back safely to {@link #OPAQUE_REGION}.</li>
 *   <li>Leaf ({@code .linear} / {@code .b_linear}): returns {@link #OPAQUE_REGION} ({@code UNKNOWN})
 *       so reads delegate to the server's in-memory/swap {@code RegionFileStorage} via {@code Priority.LOW}.</li>
 *   <li>Absent region in a confirmed Anvil directory: returns {@link #MISSING}
 *       for O(1) 1024-chunk pruning.</li>
 * </ul>
 */
public final class RegionPresenceIndex {
    static final int MAX_ENTRIES = 4096;
    private static final int MAX_PENDING_PROBES = 32;
    private static final long TTL_NS = 30_000_000_000L;
    static final long FAILURE_BACKOFF_NS = 2_000_000_000L;
    static final long OBSERVE_HALF_TTL_NS = 15_000_000_000L;
    private static final int HEADER_BYTES = 4096;
    private static final VarHandle INT_BE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);

    static final class Mask {
        final long[] known = new long[16];
        final long[] present = new long[16];

        void clear() {
            Arrays.fill(known, 0L);
            Arrays.fill(present, 0L);
        }

        void set(int x, int z, boolean exists) {
            int i = ((z & 31) << 5) | (x & 31);
            int w = i >>> 6;
            long bit = 1L << (i & 63);
            known[w] |= bit;
            if (exists) present[w] |= bit;
            else present[w] &= ~bit;
        }

        ChunkStore.Presence get(int x, int z) {
            int i = ((z & 31) << 5) | (x & 31);
            int w = i >>> 6;
            long bit = 1L << (i & 63);
            if ((known[w] & bit) == 0L) return ChunkStore.Presence.UNKNOWN;
            return (present[w] & bit) != 0L ? ChunkStore.Presence.PRESENT : ChunkStore.Presence.ABSENT;
        }

        static Mask fromHeader(byte[] table, long fileBytes) {
            if (fileBytes < HEADER_BYTES * 2L) return OPAQUE_REGION;
            Mask mask = new Mask();
            Arrays.fill(mask.known, -1L);
            for (int i = 0; i < 1024; i++) {
                int entry = (int) INT_BE.get(table, i << 2);
                if (entry == 0) continue;
                int sector = entry >>> 8;
                int count = entry & 0xFF;
                if (sector < 2 || count == 0 || ((long) (sector + count - 1) << 12) >= fileBytes) {
                    return OPAQUE_REGION;
                }
                mask.present[i >>> 6] |= 1L << (i & 63);
            }
            return mask;
        }

        void diff(Mask next, int rx, int rz, LongConsumer onChange) {
            if (onChange == null) return;
            for (int w = 0; w < 16; w++) {
                long changed = (known[w] & next.known[w]) & (present[w] ^ next.present[w]);
                while (changed != 0L) {
                    int bit = Long.numberOfTrailingZeros(changed);
                    changed &= changed - 1L;
                    int idx = (w << 6) | bit;
                    int cx = (rx << 5) | (idx & 31);
                    int cz = (rz << 5) | (idx >>> 5);
                    onChange.accept(ChunkKeys.pack(cx, cz));
                }
            }
        }
    }

    private static final Mask MISSING = new Mask();
    private static final Mask OPAQUE_REGION = new Mask();
    static { Arrays.fill(MISSING.known, -1L); }

    private static final ArrayBlockingQueue<ByteBuffer> HEADER_BUF_POOL = new ArrayBlockingQueue<>(MAX_PENDING_PROBES);

    private static final class Entry {
        Mask mask;
        long expiresAt;
        boolean probing;
        boolean probed;
        // Zero-allocation two-half rotating observation window (15s + 15s = 30s smooth TTL)
        Mask currentObs = new Mask();
        Mask previousObs = new Mask();
        long rotateAt;
        long previousUntil;

        ChunkStore.Presence observed(int x, int z, long now) {
            if (rotateAt != 0L && now - rotateAt < 0L) {
                ChunkStore.Presence p = currentObs.get(x, z);
                if (p != ChunkStore.Presence.UNKNOWN) return p;
            }
            if (previousUntil != 0L && now - previousUntil < 0L) {
                return previousObs.get(x, z);
            }
            return ChunkStore.Presence.UNKNOWN;
        }

        void recordObserved(int x, int z, boolean exists, long now) {
            if (rotateAt == 0L || now - rotateAt >= 0L) {
                if (rotateAt != 0L && now - (rotateAt + OBSERVE_HALF_TTL_NS) < 0L) {
                    Mask tmp = previousObs;
                    previousObs = currentObs;
                    currentObs = tmp;
                    currentObs.clear();
                    previousUntil = rotateAt + OBSERVE_HALF_TTL_NS;
                } else {
                    currentObs.clear();
                    previousObs.clear();
                    previousUntil = 0L;
                }
                rotateAt = now + OBSERVE_HALF_TTL_NS;
            }
            currentObs.set(x, z, exists);
        }
    }

    private final Path directory;
    private final Executor io;
    private final LongConsumer onChange;
    private final BoundedLongLruMap<Entry> entries = new BoundedLongLruMap<>(64, MAX_ENTRIES);
    private int pendingProbes;
    private volatile boolean confirmedAnvilDir;

    public RegionPresenceIndex(Path directory, Executor io, LongConsumer onChange) {
        this.directory = directory;
        this.io = io;
        this.onChange = onChange;
    }

    private Entry entry(int cx, int cz) {
        return entries.getOrCreate(ChunkKeys.regionKey(cx, cz), Entry::new);
    }

    int cachedRegionCount() {
        synchronized (this) {
            return entries.size();
        }
    }

    public synchronized void observe(int cx, int cz, boolean exists, long now) {
        Entry e = entry(cx, cz);
        if (exists && e.mask != null && e.mask.get(cx, cz) == ChunkStore.Presence.ABSENT
            && e.observed(cx, cz, now) != ChunkStore.Presence.PRESENT) {
            e.expiresAt = now;
        }
        e.recordObserved(cx, cz, exists, now);
    }

    public synchronized boolean probing(int cx, int cz) {
        Entry e = entries.peek(ChunkKeys.regionKey(cx, cz));
        return e != null && e.probing;
    }

    /** Checks only recent in-memory explicit observations without triggering disk probing. */
    public synchronized ChunkStore.Presence peekObserved(int cx, int cz, long now) {
        Entry e = entries.peek(ChunkKeys.regionKey(cx, cz));
        return e != null ? e.observed(cx, cz, now) : ChunkStore.Presence.UNKNOWN;
    }

    public synchronized ChunkStore.Presence get(int cx, int cz, long now) {
        Entry e = entry(cx, cz);
        ChunkStore.Presence obs = e.observed(cx, cz, now);
        if (obs != ChunkStore.Presence.UNKNOWN) return obs;
        if (e.probed && now - e.expiresAt < 0L) {
            return e.mask != null ? e.mask.get(cx, cz) : ChunkStore.Presence.UNKNOWN;
        }
        if (!e.probing && io != null && pendingProbes < MAX_PENDING_PROBES) {
            e.probing = true;
            pendingProbes++;
            int rx = cx >> 5, rz = cz >> 5;
            try {
                io.execute(() -> {
                    Mask next = null;
                    boolean completed = false;
                    try {
                        next = readRegion(rx, rz);
                        completed = true;
                    } catch (IOException | RuntimeException ex) {
                        next = null;
                        completed = true;
                    } finally {
                        long doneAt = System.nanoTime();
                        Mask prev;
                        synchronized (this) {
                            prev = e.mask;
                            if (completed) {
                                if (next != null) {
                                    e.mask = next;
                                    e.expiresAt = doneAt + TTL_NS;
                                } else {
                                    e.expiresAt = doneAt + FAILURE_BACKOFF_NS;
                                }
                                e.probed = true;
                            }
                            e.probing = false;
                            pendingProbes--;
                        }
                        if (completed && prev != null && next != null && prev != next && onChange != null) {
                            prev.diff(next, rx, rz, onChange);
                        }
                    }
                });
            } catch (RuntimeException rejected) {
                e.probing = false;
                pendingProbes--;
                e.probed = true;
                e.expiresAt = System.nanoTime() + FAILURE_BACKOFF_NS;
            }
        }
        return e.mask != null ? e.mask.get(cx, cz) : ChunkStore.Presence.UNKNOWN;
    }

    private Mask readRegion(int rx, int rz) throws IOException {
        if (directory == null || !Files.isDirectory(directory)) return OPAQUE_REGION;
        String stem = "r." + rx + "." + rz;
        if (Files.exists(directory.resolve(stem + ".linear")) || Files.exists(directory.resolve(stem + ".b_linear"))) {
            return OPAQUE_REGION;
        }
        Path file = directory.resolve(stem + ".mca");
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            confirmedAnvilDir = true;
            long bytes = ch.size();
            if (bytes < HEADER_BYTES * 2L) return OPAQUE_REGION;
            ByteBuffer buf = HEADER_BUF_POOL.poll();
            if (buf == null) buf = ByteBuffer.allocate(HEADER_BYTES);
            try {
                buf.clear();
                int total = 0;
                while (total < HEADER_BYTES) {
                    int n = ch.read(buf);
                    if (n < 0) break;
                    total += n;
                }
                if (total < HEADER_BYTES) return OPAQUE_REGION;
                return Mask.fromHeader(buf.array(), bytes);
            } finally {
                HEADER_BUF_POOL.offer(buf);
            }
        } catch (NoSuchFileException missing) {
            if (confirmedAnvilDir) return MISSING;
            try (var files = Files.newDirectoryStream(directory, "r.*.*.mca")) {
                if (files.iterator().hasNext()) {
                    confirmedAnvilDir = true;
                    return MISSING;
                }
                return OPAQUE_REGION;
            }
        }
    }

    static Mask read(Path dir, int rx, int rz) throws IOException {
        return new RegionPresenceIndex(dir, null, null).readRegion(rx, rz);
    }
}
