package dev.skyhorizons.chunk;

import dev.skyhorizons.stream.HorizonPacer;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.function.LongConsumer;

public final class RegionPresenceIndex {
    enum State { UNKNOWN, EMPTY, PRESENT }
    private static final long TTL = 30_000_000_000L;
    private static final int LIMIT = 4096;

    static final class Mask {
        private final long[] known = new long[16], present = new long[16];

        void set(int x, int z, boolean exists) {
            int slot = (z & 31) * 32 + (x & 31);
            long bit = 1L << slot;
            known[slot >> 6] |= bit;
            if (exists) present[slot >> 6] |= bit;
            else present[slot >> 6] &= ~bit;
        }

        State get(int x, int z) {
            int slot = (z & 31) * 32 + (x & 31);
            long bit = 1L << slot;
            if ((known[slot >> 6] & bit) == 0) return State.UNKNOWN;
            return (present[slot >> 6] & bit) == 0 ? State.EMPTY : State.PRESENT;
        }

        // Builds a complete 1024-chunk presence mask directly from a 4 KiB Anvil header using 16 word stores.
        static Mask fromHeader(ByteBuffer table, long bytes) {
            var result = new Mask();
            Arrays.fill(result.known, -1L);
            long[] present = result.present;
            for (int w = 0; w < 16; w++) {
                long word = 0L;
                for (int b = 0; b < 64; b++) {
                    int value = table.getInt();
                    if (value != 0) {
                        int offset = value >>> 8, length = value & 255;
                        if (offset < 2 || length == 0 || (offset + length - 1) * 4096L >= bytes) return null;
                        word |= 1L << b;
                    }
                }
                present[w] = word;
            }
            return result;
        }

        // Emits packed chunk coordinates whose known presence bit flipped between two region headers.
        void diff(Mask next, int rx, int rz, LongConsumer onChange) {
            int baseX = rx << 5, baseZ = rz << 5;
            for (int w = 0; w < 16; w++) {
                long changed = (known[w] & next.known[w]) & (present[w] ^ next.present[w]);
                while (changed != 0L) {
                    int bit = Long.numberOfTrailingZeros(changed);
                    changed &= changed - 1;
                    int slot = (w << 6) | bit;
                    onChange.accept(HorizonPacer.key(baseX + (slot & 31), baseZ + (slot >> 5)));
                }
            }
        }
    }

    private static final Mask MISSING = new Mask();
    private static final ThreadLocal<ByteBuffer> HEADER_BUFFER = ThreadLocal.withInitial(() -> ByteBuffer.allocate(4096));
    static { Arrays.fill(MISSING.known, -1L); }

    private static final class Entry {
        Mask mask;
        boolean pending, probed;
        long expires;
        Mask observed, previous;
        long rotateAt, previousUntil;

        State observed(int x, int z, long now) {
            if (observed != null && now - rotateAt < TTL / 2) {
                State state = observed.get(x, z);
                if (state != State.UNKNOWN) return state;
            }
            return previous != null && now - previousUntil < 0 ? previous.get(x, z) : State.UNKNOWN;
        }
    }

    private final Long2ObjectLinkedOpenHashMap<Entry> regions = new Long2ObjectLinkedOpenHashMap<>(64, .75f);
    private final Path directory;
    private final Executor io;
    private final LongConsumer onChange;
    private int pending;

    RegionPresenceIndex(Path directory, Executor io) {
        this(directory, io, null);
    }

    RegionPresenceIndex(Path directory, Executor io, LongConsumer onChange) {
        this.directory = directory;
        this.io = io;
        this.onChange = onChange;
    }

    private Entry entry(int x, int z) {
        long key = HorizonPacer.key(x >> 5, z >> 5);
        Entry entry = regions.getAndMoveToLast(key);
        if (entry == null) {
            entry = new Entry();
            regions.put(key, entry);
            if (regions.size() > LIMIT) regions.removeFirst();
        }
        return entry;
    }

    synchronized void observe(int x, int z, boolean exists, long now) {
        var entry = entry(x, z);
        // Keep the previous half-window so an edit just before rotation survives the boundary.
        if (entry.observed == null || now - entry.rotateAt >= 0) {
            entry.previous = entry.observed;
            entry.previousUntil = entry.rotateAt + TTL / 2;
            entry.observed = new Mask();
            entry.rotateAt = now + TTL / 2;
        }
        if (exists && entry.mask != null && entry.mask.get(x, z) == State.EMPTY
            && entry.observed(x, z, now) != State.PRESENT) entry.expires = now;
        entry.observed.set(x, z, exists);
    }

    synchronized boolean probing(int x, int z) {
        return entry(x, z).pending;
    }

    synchronized State get(int x, int z, long now) {
        Entry entry = entry(x, z);
        State observation = entry.observed(x, z, now);
        if (observation != State.UNKNOWN) return observation;
        if (directory != null && !entry.pending && (!entry.probed || now - entry.expires >= 0) && pending < 32) {
            pending++;
            entry.pending = true;
            int rx = x >> 5, rz = z >> 5;
            io.execute(() -> {
                Mask result;
                try {
                    result = read(directory, rx, rz);
                } catch (IOException | RuntimeException e) {
                    result = null; // An unreadable header must go through the server's storage layer.
                }
                Mask prev;
                synchronized (this) {
                    prev = entry.mask;
                    entry.mask = result;
                    entry.probed = true;
                    entry.pending = false;
                    pending--;
                    entry.expires = System.nanoTime() + TTL;
                }
                if (onChange != null && prev != null && result != null && prev != result) {
                    prev.diff(result, rx, rz, onChange);
                }
            });
        }
        return entry.mask == null ? State.UNKNOWN : entry.mask.get(x, z);
    }

    static Mask read(Path dir, int rx, int rz) throws IOException {
        String stem = "r." + rx + "." + rz;
        if (!Files.isDirectory(dir) || !Files.notExists(dir.resolve(stem + ".linear"))) return null;
        var path = dir.resolve(stem + ".mca");
        try (var file = FileChannel.open(path, StandardOpenOption.READ)) {
            long bytes = file.size();
            if (bytes < 8192) return null;
            var table = HEADER_BUFFER.get();
            table.clear();
            while (table.hasRemaining()) if (file.read(table) <= 0) return null;
            table.flip();
            return Mask.fromHeader(table, bytes);
        } catch (NoSuchFileException e) {
            // Only recognize an absent region in a confirmed Anvil directory.
            try (var files = Files.newDirectoryStream(dir, "r.*.*.mca")) {
                return files.iterator().hasNext() ? MISSING : null;
            }
        }
    }
}
