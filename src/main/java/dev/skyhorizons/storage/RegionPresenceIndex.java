package dev.skyhorizons.storage;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ScratchPool;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.function.LongConsumer;

/**
 * Asynchronous 4 KiB Anvil (.mca) region header bitmap index.
 * Uses {@link ChunkKeys} and {@link ScratchPool} with zero NMS dependencies.
 */
public final class RegionPresenceIndex {
    private static final long TTL_NS = 10_000_000_000L;
    private static final long OBSERVE_TTL_NS = 30_000_000_000L;
    private static final int HEADER_BYTES = 4096;

    static final class Mask {
        final long[] known = new long[16];
        final long[] present = new long[16];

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

        static Mask fromHeader(ByteBuffer table, long fileBytes) {
            Mask mask = new Mask();
            Arrays.fill(mask.known, -1L);
            if (fileBytes < HEADER_BYTES * 2L) return mask;
            for (int i = 0; i < 1024; i++) {
                int entry = table.getInt(i << 2);
                int sector = entry >>> 8;
                int count = entry & 0xFF;
                if (sector >= 2 && count > 0 && ((long) (sector + count) << 12) <= fileBytes) {
                    mask.present[i >>> 6] |= 1L << (i & 63);
                }
            }
            return mask;
        }

        void diff(Mask next, int rx, int rz, LongConsumer onChange) {
            if (onChange == null) return;
            for (int w = 0; w < 16; w++) {
                long becamePresent = (~present[w]) & next.present[w];
                while (becamePresent != 0L) {
                    int bit = Long.numberOfTrailingZeros(becamePresent);
                    becamePresent &= becamePresent - 1L;
                    int idx = (w << 6) | bit;
                    int cx = (rx << 5) | (idx & 31);
                    int cz = (rz << 5) | (idx >>> 5);
                    onChange.accept(ChunkKeys.pack(cx, cz));
                }
            }
        }
    }

    private static final Mask MISSING = new Mask();
    static { Arrays.fill(MISSING.known, -1L); }

    private static final ScratchPool<ByteBuffer> HEADER_BUF = ScratchPool.of(() -> ByteBuffer.allocate(HEADER_BYTES));

    private static final class Entry {
        Mask mask;
        long expiresAt;
        boolean probing;
        final Mask observed = new Mask();
        long observedUntil;

        ChunkStore.Presence observed(int x, int z, long now) {
            if (now >= observedUntil) return ChunkStore.Presence.UNKNOWN;
            return observed.get(x, z);
        }
    }

    private final Path directory;
    private final Executor io;
    private final LongConsumer onChange;
    private final Long2ObjectOpenHashMap<Entry> entries = new Long2ObjectOpenHashMap<>();

    public RegionPresenceIndex(Path directory, Executor io, LongConsumer onChange) {
        this.directory = directory;
        this.io = io;
        this.onChange = onChange;
    }

    private Entry entry(int cx, int cz) {
        long key = ChunkKeys.regionKey(cx, cz);
        Entry e = entries.get(key);
        if (e == null) {
            e = new Entry();
            entries.put(key, e);
        }
        return e;
    }

    public synchronized void observe(int cx, int cz, boolean exists, long now) {
        Entry e = entry(cx, cz);
        if (now >= e.observedUntil) {
            Arrays.fill(e.observed.known, 0L);
            Arrays.fill(e.observed.present, 0L);
        }
        e.observed.set(cx, cz, exists);
        e.observedUntil = now + OBSERVE_TTL_NS;
    }

    public synchronized boolean probing(int cx, int cz) {
        Entry e = entries.get(ChunkKeys.regionKey(cx, cz));
        return e != null && e.probing;
    }

    public synchronized ChunkStore.Presence get(int cx, int cz, long now) {
        Entry e = entry(cx, cz);
        ChunkStore.Presence obs = e.observed(cx, cz, now);
        if (obs != ChunkStore.Presence.UNKNOWN) return obs;
        if (e.mask != null && now < e.expiresAt) return e.mask.get(cx, cz);
        if (!e.probing && io != null) {
            e.probing = true;
            int rx = cx >> 5, rz = cz >> 5;
            io.execute(() -> {
                Mask next;
                try {
                    next = read(directory, rx, rz);
                } catch (IOException ex) {
                    next = null;
                }
                long doneAt = System.nanoTime();
                Mask prev;
                synchronized (this) {
                    prev = e.mask;
                    if (next != null) {
                        e.mask = next;
                        e.expiresAt = doneAt + TTL_NS;
                    } else {
                        e.expiresAt = doneAt + 2_000_000_000L;
                    }
                    e.probing = false;
                }
                if (prev != null && next != null && onChange != null) {
                    prev.diff(next, rx, rz, onChange);
                }
            });
        }
        return e.mask != null ? e.mask.get(cx, cz) : ChunkStore.Presence.UNKNOWN;
    }

    static Mask read(Path dir, int rx, int rz) throws IOException {
        Path file = dir.resolve("r." + rx + "." + rz + ".mca");
        if (!Files.exists(file)) return MISSING;
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long bytes = ch.size();
            if (bytes < HEADER_BYTES) return MISSING;
            ByteBuffer buf = HEADER_BUF.get();
            buf.clear();
            int total = 0;
            while (total < HEADER_BYTES) {
                int n = ch.read(buf);
                if (n < 0) break;
                total += n;
            }
            if (total < HEADER_BYTES) return MISSING;
            buf.flip();
            return Mask.fromHeader(buf, bytes);
        } catch (NoSuchFileException missing) {
            return MISSING;
        }
    }
}
