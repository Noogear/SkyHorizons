package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;

import java.util.ArrayList;
import java.util.List;

// Per-window coalesced block-change buffer with count and consecutive-window circuit breakers.
public final class BlockDeltaBuffer {
    static final int MAX_TRACKED_CHUNKS = 4096;
    static final int MAX_STREAK_CHUNKS = 8192;

    enum Result { QUEUED, TRIPPED, IGNORED }

    record Batch(long chunkPos, Int2ObjectOpenHashMap<ShortOpenHashSet> sections, int totalBlocks) {}

    private static final class Entry {
        final Int2ObjectOpenHashMap<ShortOpenHashSet> sections = new Int2ObjectOpenHashMap<>(2);
        int count;

        void add(int sectionY, short localPos) {
            var set = sections.get(sectionY);
            if (set == null) {
                set = new ShortOpenHashSet(8);
                sections.put(sectionY, set);
            }
            if (set.add(localPos)) count++;
        }
    }

    private final int maxBlocksPerChunk;
    private final int maxConsecutiveWindows;
    private final Long2ObjectOpenHashMap<Entry> pending = new Long2ObjectOpenHashMap<>();
    private final Long2LongLinkedOpenHashMap streakInfo = new Long2LongLinkedOpenHashMap();
    private long windowSeq;

    {
        streakInfo.defaultReturnValue(0L);
    }

    BlockDeltaBuffer(int maxBlocksPerChunk, int maxConsecutiveWindows) {
        this.maxBlocksPerChunk = maxBlocksPerChunk;
        this.maxConsecutiveWindows = maxConsecutiveWindows;
    }

    Result record(long chunkPos, int sectionY, short localPos) {
        if (maxBlocksPerChunk <= 0) return Result.IGNORED;
        Entry entry = getOrCreate(chunkPos);
        if (entry == null) return Result.TRIPPED;
        entry.add(sectionY, localPos);
        if (entry.count > maxBlocksPerChunk) {
            pending.remove(chunkPos);
            return Result.TRIPPED;
        }
        return Result.QUEUED;
    }

    Result recordSection(long chunkPos, int sectionY, short[] positions) {
        if (maxBlocksPerChunk <= 0 || positions == null || positions.length == 0) return Result.IGNORED;
        Entry entry = getOrCreate(chunkPos);
        if (entry == null) return Result.TRIPPED;
        for (short localPos : positions) {
            entry.add(sectionY, localPos);
            if (entry.count > maxBlocksPerChunk) {
                pending.remove(chunkPos);
                return Result.TRIPPED;
            }
        }
        return Result.QUEUED;
    }

    void advanceWindow() {
        windowSeq++;
    }

    List<Batch> drain(LongArrayList trippedOut) {
        windowSeq++;
        if (pending.isEmpty()) return List.of();
        List<Batch> ready = new ArrayList<>(pending.size());
        for (var it = pending.long2ObjectEntrySet().fastIterator(); it.hasNext();) {
            var e = it.next();
            long pos = e.getLongKey();
            Entry entry = e.getValue();
            if (maxConsecutiveWindows > 0 && bumpStreak(pos) > maxConsecutiveWindows) {
                trippedOut.add(pos);
            } else {
                ready.add(new Batch(pos, entry.sections, entry.count));
            }
        }
        pending.clear();
        return ready;
    }

    List<Batch> drain(List<Long> trippedOut) {
        LongArrayList raw = new LongArrayList();
        List<Batch> ready = drain(raw);
        for (int i = 0, n = raw.size(); i < n; i++) trippedOut.add(raw.getLong(i));
        return ready;
    }

    void discard(long chunkPos) {
        pending.remove(chunkPos);
    }

    void clear(long chunkPos) {
        pending.remove(chunkPos);
        streakInfo.remove(chunkPos);
    }

    void clearAll() {
        pending.clear();
        streakInfo.clear();
    }

    int pendingChunks() {
        return pending.size();
    }

    private Entry getOrCreate(long chunkPos) {
        Entry entry = pending.get(chunkPos);
        if (entry == null) {
            if (pending.size() >= MAX_TRACKED_CHUNKS) return null;
            entry = new Entry();
            pending.put(chunkPos, entry);
        }
        return entry;
    }

    private int bumpStreak(long pos) {
        long packed = streakInfo.getAndMoveToLast(pos);
        long prevWindow = packed >>> 32;
        int nextStreak = (prevWindow + 1 == windowSeq) ? ((int) packed) + 1 : 1;
        streakInfo.put(pos, (windowSeq << 32) | (nextStreak & 0xffffffffL));
        if (streakInfo.size() > MAX_STREAK_CHUNKS) streakInfo.removeFirstLong();
        return nextStreak;
    }
}
