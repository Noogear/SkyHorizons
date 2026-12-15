package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

// Per-window coalesced block-change buffer storing exact BlockStates for zero-main-thread packet synthesis.
public final class BlockDeltaBuffer {
    static final int MAX_TRACKED_CHUNKS = 4096;
    static final int MAX_STREAK_CHUNKS = 8192;

    enum Result { QUEUED, TRIPPED, IGNORED }

    record Batch(long chunkPos, Int2ObjectOpenHashMap<Short2ObjectOpenHashMap<BlockState>> sections, int totalBlocks) {}

    private static final class Entry {
        final Int2ObjectOpenHashMap<Short2ObjectOpenHashMap<BlockState>> sections = new Int2ObjectOpenHashMap<>(2);
        int count;

        void put(int sectionY, short localPos, BlockState state) {
            var map = sections.get(sectionY);
            if (map == null) {
                map = new Short2ObjectOpenHashMap<>(8);
                sections.put(sectionY, map);
            }
            if (map.put(localPos, state) == null) count++;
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

    Result record(long chunkPos, int sectionY, short localPos, BlockState state) {
        if (maxBlocksPerChunk <= 0 || state == null) return Result.IGNORED;
        Entry entry = getOrCreate(chunkPos);
        if (entry == null) return Result.TRIPPED;
        entry.put(sectionY, localPos, state);
        if (entry.count > maxBlocksPerChunk) {
            pending.remove(chunkPos);
            return Result.TRIPPED;
        }
        return Result.QUEUED;
    }

    Result recordSection(long chunkPos, int sectionY, short[] positions, BlockState[] states) {
        if (maxBlocksPerChunk <= 0 || positions == null || states == null
            || positions.length == 0 || positions.length != states.length) return Result.IGNORED;
        Entry entry = getOrCreate(chunkPos);
        if (entry == null) return Result.TRIPPED;
        for (int i = 0; i < positions.length; i++) {
            BlockState state = states[i];
            if (state == null) continue;
            entry.put(sectionY, positions[i], state);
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
