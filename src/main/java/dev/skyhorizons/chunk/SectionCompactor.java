package dev.skyhorizons.chunk;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.List;

// Losslessly compacts fragmented block-state palettes on copied/offline sections for smaller packets,
// and optionally applies distant-chunk Anti-Xray hiding in the same zero-allocation pass.
public final class SectionCompactor {
    private static final int SECTION_VOLUME = 4096;
    private static final int WORDS_4BIT = 256;
    private static final int SLOTS_4BIT = 16;
    private static final int FLAG_COMPACTED = 1;
    private static final int FLAG_OBFUSCATED = 2;

    private static final ThreadLocal<Buffers> BUFFERS = ThreadLocal.withInitial(Buffers::new);
    // PalettedContainer.strategy is private on Folia/Paper 26.1 and public on 26.3+.
    private static final VarHandle STRATEGY = resolveStrategyHandle();

    private static VarHandle resolveStrategyHandle() {
        try {
            return MethodHandles.privateLookupIn(PalettedContainer.class, MethodHandles.lookup())
                .findVarHandle(PalettedContainer.class, "strategy", Strategy.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot resolve PalettedContainer.strategy", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Strategy<BlockState> strategyOf(PalettedContainer<BlockState> container) {
        return (Strategy<BlockState>) STRATEGY.get(container);
    }

    private static final class Buffers {
        final int[] unpacked = new int[SECTION_VOLUME];
        int[] counts = new int[256];
        int[] order = new int[256];
        int[] remap = new int[256];
        boolean[] hiddenSlots = new boolean[256];

        void ensure(int size) {
            if (counts.length < size) {
                counts = new int[size];
                order = new int[size];
                remap = new int[size];
                hiddenSlots = new boolean[size];
            }
        }
    }

    public static boolean compact(LevelChunkSection section) {
        return compactInternal(section, 0, null) != 0;
    }

    // Returns true if Anti-Xray replaced at least one block state in this section (marking the chunk stripped).
    public static boolean compactAndObfuscate(LevelChunkSection section, int sectionY, AntiXray antiXray) {
        return (compactInternal(section, sectionY, antiXray) & FLAG_OBFUSCATED) != 0;
    }

    // Bit 0: palette compacted; Bit 1: at least one block obfuscated by Anti-Xray.
    private static int compactInternal(LevelChunkSection section, int sectionY, AntiXray antiXray) {
        if (section == null || section.hasOnlyAir()) return 0;
        PalettedContainer<BlockState> states = section.getStates();
        var data = states.data;
        BitStorage storage = data.storage();
        int currentBits = storage.getBits();
        Palette<BlockState> origPal = data.palette();
        boolean checkXray = antiXray != null && antiXray.affectsSection(sectionY);

        if (currentBits == 0) {
            return checkXray ? obfuscateSingleValue(states, origPal.valueFor(0), sectionY, antiXray) : 0;
        }
        if (origPal instanceof GlobalPalette<?>) {
            return checkXray && obfuscateGlobal(storage, sectionY, antiXray) ? FLAG_OBFUSCATED : 0;
        }

        int origSize = origPal.getSize();
        if (origSize <= 1) return 0;

        Buffers buf = BUFFERS.get();
        buf.ensure(Math.max(SLOTS_4BIT, origSize + 1));

        BlockState replacement = null;
        int replacementSlot = -1;
        boolean anyHiddenSlot = false;
        if (checkXray) {
            replacement = antiXray.replacement(sectionY);
            for (int i = 0; i < origSize; i++) {
                BlockState state = origPal.valueFor(i);
                if (state == replacement) replacementSlot = i;
                boolean hide = state != replacement && antiXray.isHidden(state);
                buf.hiddenSlots[i] = hide;
                anyHiddenSlot |= hide;
            }
        }

        int totalSlots = anyHiddenSlot && replacementSlot < 0 ? origSize + 1 : origSize;
        if (anyHiddenSlot && replacementSlot < 0) replacementSlot = origSize;

        boolean direct4Bit = !anyHiddenSlot && BitWords.isRaw4Bit(storage, currentBits);
        boolean obfuscated = false;
        if (direct4Bit) {
            Arrays.fill(buf.counts, 0, SLOTS_4BIT, 0);
            BitWords.count4Bit(storage.getRaw(), buf.counts);
        } else {
            obfuscated = unpackAndCount(storage, buf.unpacked, buf.counts, origSize, totalSlots,
                anyHiddenSlot, buf.hiddenSlots, replacementSlot, antiXray, sectionY);
        }

        int active = 0;
        int maxCount = 0;
        int[] counts = buf.counts;
        int[] order = buf.order;
        for (int i = 0; i < totalSlots; i++) {
            int c = counts[i];
            if (c > 0) {
                order[active++] = i;
                if (c > maxCount) maxCount = c;
            }
        }

        int targetBits = active <= 1 ? 0 : Math.max(4, 32 - Integer.numberOfLeadingZeros(active - 1));
        boolean dominantNotZero = maxCount >= 2048 && counts[0] < maxCount;
        if (!obfuscated && targetBits >= currentBits && active == origSize && !dominantNotZero) {
            return 0;
        }

        var strategy = strategyOf(states);
        if (active <= 1) {
            int soleSlot = active == 0 ? 0 : order[0];
            BlockState sole = slotState(soleSlot, origSize, origPal, replacement);
            states.data = new PalettedContainer<>(sole, strategy).data;
            return obfuscated ? (FLAG_COMPACTED | FLAG_OBFUSCATED) : FLAG_COMPACTED;
        }

        sortByFrequencyDesc(order, counts, active);

        BlockState top = slotState(order[0], origSize, origPal, replacement);
        BlockState second = slotState(order[1], origSize, origPal, replacement);
        var fresh = new PalettedContainer<>(top, strategy);
        int[] remap = buf.remap;
        remap[order[1]] = fresh.onResize(targetBits, second);
        Palette<BlockState> finalPal = fresh.data.palette();
        remap[order[0]] = finalPal.idFor(top, fresh);
        for (int i = 2; i < active; i++) {
            int oldSlot = order[i];
            remap[oldSlot] = finalPal.idFor(slotState(oldSlot, origSize, origPal, replacement), fresh);
        }

        writeRemappedStorage(storage, fresh.data.storage(), targetBits, origSize, buf.unpacked, remap, direct4Bit);
        states.data = fresh.data;
        return obfuscated ? (FLAG_COMPACTED | FLAG_OBFUSCATED) : FLAG_COMPACTED;
    }

    private static BlockState slotState(int slot, int origSize, Palette<BlockState> origPal, BlockState replacement) {
        return slot == origSize ? replacement : origPal.valueFor(slot);
    }

    private static int obfuscateSingleValue(PalettedContainer<BlockState> states, BlockState sole,
                                            int sectionY, AntiXray antiXray) {
        if (!antiXray.isHidden(sole)) return 0;
        BlockState rep = antiXray.replacement(sectionY);
        if (rep == sole) return 0;
        int maxLocalY = antiXray.maxLocalY(sectionY);
        var strategy = strategyOf(states);
        if (maxLocalY >= 16) {
            states.data = new PalettedContainer<>(rep, strategy).data;
            return FLAG_COMPACTED | FLAG_OBFUSCATED;
        }
        // Section straddles maxBlockHeight: replace blocks below maxLocalY only.
        var fresh = new PalettedContainer<>(sole, strategy);
        int repId = fresh.onResize(4, rep);
        int soleId = fresh.data.palette().idFor(sole, fresh);
        BitStorage freshStorage = fresh.data.storage();
        int cutoff = maxLocalY << 8; // y * 256 in yzx layout
        for (int i = 0; i < cutoff; i++) freshStorage.set(i, repId);
        if (soleId != 0) {
            for (int i = cutoff; i < SECTION_VOLUME; i++) freshStorage.set(i, soleId);
        }
        states.data = fresh.data;
        return FLAG_COMPACTED | FLAG_OBFUSCATED;
    }

    private static boolean unpackAndCount(BitStorage storage, int[] unpacked, int[] counts, int origSize, int totalSlots,
                                          boolean anyHiddenSlot, boolean[] hiddenSlots, int replacementSlot,
                                          AntiXray antiXray, int sectionY) {
        Arrays.fill(counts, 0, totalSlots, 0);
        storage.unpack(unpacked);
        if (!anyHiddenSlot) {
            for (int i = 0; i < SECTION_VOLUME; i++) {
                int id = unpacked[i];
                if (id >= 0 && id < origSize) counts[id]++;
            }
            return false;
        }
        boolean obfuscated = false;
        int cutoff = antiXray.maxLocalY(sectionY) << 8;
        for (int i = 0; i < cutoff; i++) {
            int id = unpacked[i];
            if (id >= 0 && id < origSize) {
                if (hiddenSlots[id]) {
                    unpacked[i] = replacementSlot;
                    counts[replacementSlot]++;
                    obfuscated = true;
                } else {
                    counts[id]++;
                }
            }
        }
        for (int i = cutoff; i < SECTION_VOLUME; i++) {
            int id = unpacked[i];
            if (id >= 0 && id < origSize) counts[id]++;
        }
        return obfuscated;
    }

    private static void sortByFrequencyDesc(int[] order, int[] counts, int active) {
        // Insertion sort active palette slots by descending frequency so ID 0 is the most common block.
        for (int i = 1; i < active; i++) {
            int key = order[i];
            int keyCount = counts[key];
            int j = i - 1;
            while (j >= 0 && counts[order[j]] < keyCount) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = key;
        }
    }

    private static void writeRemappedStorage(BitStorage src, BitStorage dst, int targetBits, int origSize,
                                             int[] unpacked, int[] remap, boolean direct4Bit) {
        if (direct4Bit) {
            if (BitWords.isRaw4Bit(dst, targetBits)) {
                BitWords.remap4Bit(src.getRaw(), dst.getRaw(), origSize, remap);
                return;
            }
            src.unpack(unpacked);
        }
        BitWords.packRemapped(dst, targetBits, unpacked, remap);
    }

    // Word-level 64-bit packing/counting kernels over BitStorage.getRaw() to avoid per-block division and RMW overhead.
    static final class BitWords {
        private BitWords() {}

        static boolean isRaw4Bit(BitStorage storage, int bits) {
            return bits == 4 && storage.getRaw().length == WORDS_4BIT;
        }

        static void count4Bit(long[] srcRaw, int[] counts) {
            for (int w = 0; w < WORDS_4BIT; w++) {
                long word = srcRaw[w];
                counts[(int) (word & 0xFL)]++;
                counts[(int) ((word >>> 4) & 0xFL)]++;
                counts[(int) ((word >>> 8) & 0xFL)]++;
                counts[(int) ((word >>> 12) & 0xFL)]++;
                counts[(int) ((word >>> 16) & 0xFL)]++;
                counts[(int) ((word >>> 20) & 0xFL)]++;
                counts[(int) ((word >>> 24) & 0xFL)]++;
                counts[(int) ((word >>> 28) & 0xFL)]++;
                counts[(int) ((word >>> 32) & 0xFL)]++;
                counts[(int) ((word >>> 36) & 0xFL)]++;
                counts[(int) ((word >>> 40) & 0xFL)]++;
                counts[(int) ((word >>> 44) & 0xFL)]++;
                counts[(int) ((word >>> 48) & 0xFL)]++;
                counts[(int) ((word >>> 52) & 0xFL)]++;
                counts[(int) ((word >>> 56) & 0xFL)]++;
                counts[(int) ((word >>> 60) & 0xFL)]++;
            }
        }

        static void remap4Bit(long[] srcRaw, long[] dstRaw, int origSize, int[] remap) {
            if (origSize < SLOTS_4BIT) Arrays.fill(remap, origSize, SLOTS_4BIT, 0);
            for (int w = 0; w < WORDS_4BIT; w++) {
                long word = srcRaw[w];
                dstRaw[w] = ((long) remap[(int) (word & 0xFL)])
                    | (((long) remap[(int) ((word >>> 4) & 0xFL)]) << 4)
                    | (((long) remap[(int) ((word >>> 8) & 0xFL)]) << 8)
                    | (((long) remap[(int) ((word >>> 12) & 0xFL)]) << 12)
                    | (((long) remap[(int) ((word >>> 16) & 0xFL)]) << 16)
                    | (((long) remap[(int) ((word >>> 20) & 0xFL)]) << 20)
                    | (((long) remap[(int) ((word >>> 24) & 0xFL)]) << 24)
                    | (((long) remap[(int) ((word >>> 28) & 0xFL)]) << 28)
                    | (((long) remap[(int) ((word >>> 32) & 0xFL)]) << 32)
                    | (((long) remap[(int) ((word >>> 36) & 0xFL)]) << 36)
                    | (((long) remap[(int) ((word >>> 40) & 0xFL)]) << 40)
                    | (((long) remap[(int) ((word >>> 44) & 0xFL)]) << 44)
                    | (((long) remap[(int) ((word >>> 48) & 0xFL)]) << 48)
                    | (((long) remap[(int) ((word >>> 52) & 0xFL)]) << 52)
                    | (((long) remap[(int) ((word >>> 56) & 0xFL)]) << 56)
                    | (((long) remap[(int) ((word >>> 60) & 0xFL)]) << 60);
            }
        }

        static void packRemapped(BitStorage dst, int bits, int[] unpacked, int[] remap) {
            long[] raw = dst.getRaw();
            if (bits == 4 && raw.length == WORDS_4BIT) {
                pack4Bit(raw, unpacked, remap);
                return;
            }
            int valuesPerLong = 64 / bits;
            int fullWords = SECTION_VOLUME / valuesPerLong;
            if (raw.length == fullWords + (SECTION_VOLUME % valuesPerLong == 0 ? 0 : 1)) {
                packGeneralWords(raw, bits, valuesPerLong, fullWords, unpacked, remap);
                return;
            }
            for (int i = 0; i < SECTION_VOLUME; i++) dst.set(i, remap[unpacked[i]]);
        }

        private static void pack4Bit(long[] dstRaw, int[] unpacked, int[] remap) {
            for (int w = 0, i = 0; w < WORDS_4BIT; w++, i += SLOTS_4BIT) {
                dstRaw[w] = ((long) remap[unpacked[i]])
                    | (((long) remap[unpacked[i + 1]]) << 4)
                    | (((long) remap[unpacked[i + 2]]) << 8)
                    | (((long) remap[unpacked[i + 3]]) << 12)
                    | (((long) remap[unpacked[i + 4]]) << 16)
                    | (((long) remap[unpacked[i + 5]]) << 20)
                    | (((long) remap[unpacked[i + 6]]) << 24)
                    | (((long) remap[unpacked[i + 7]]) << 28)
                    | (((long) remap[unpacked[i + 8]]) << 32)
                    | (((long) remap[unpacked[i + 9]]) << 36)
                    | (((long) remap[unpacked[i + 10]]) << 40)
                    | (((long) remap[unpacked[i + 11]]) << 44)
                    | (((long) remap[unpacked[i + 12]]) << 48)
                    | (((long) remap[unpacked[i + 13]]) << 52)
                    | (((long) remap[unpacked[i + 14]]) << 56)
                    | (((long) remap[unpacked[i + 15]]) << 60);
            }
        }

        private static void packGeneralWords(long[] dstRaw, int bits, int valuesPerLong, int fullWords,
                                             int[] unpacked, int[] remap) {
            int idx = 0;
            for (int w = 0; w < fullWords; w++) {
                long word = 0L;
                int shift = 0;
                for (int k = 0; k < valuesPerLong; k++) {
                    word |= ((long) remap[unpacked[idx++]]) << shift;
                    shift += bits;
                }
                dstRaw[w] = word;
            }
            if (idx < SECTION_VOLUME) {
                long word = 0L;
                int shift = 0;
                while (idx < SECTION_VOLUME) {
                    word |= ((long) remap[unpacked[idx++]]) << shift;
                    shift += bits;
                }
                dstRaw[fullWords] = word;
            }
        }
    }

    private static boolean obfuscateGlobal(BitStorage storage, int sectionY, AntiXray antiXray) {
        int repId = Block.BLOCK_STATE_REGISTRY.getId(antiXray.replacement(sectionY));
        if (repId < 0) return false;
        int cutoff = antiXray.maxLocalY(sectionY) << 8;
        int[] unpacked = BUFFERS.get().unpacked;
        storage.unpack(unpacked);
        boolean modified = false;
        for (int i = 0; i < cutoff; i++) {
            int id = unpacked[i];
            if (id != repId && antiXray.isHiddenId(id)) {
                storage.set(i, repId);
                modified = true;
            }
        }
        return modified;
    }

    public static final class AntiXray {
        private final boolean[] hidden;
        private final int maxBlockHeight;
        private final BlockState aboveZero;
        private final BlockState belowZero;

        public AntiXray(boolean[] hidden, int maxBlockHeight, BlockState aboveZero, BlockState belowZero) {
            this.hidden = hidden;
            this.maxBlockHeight = maxBlockHeight;
            this.aboveZero = aboveZero;
            this.belowZero = belowZero;
        }

        public static AntiXray fromLevel(ServerLevel level) {
            var cfg = level.paperConfig().anticheat.antiXray;
            if (!cfg.enabled || cfg.hiddenBlocks == null || cfg.hiddenBlocks.isEmpty()) return null;
            if (cfg.maxBlockHeight <= level.getMinY()) return null;

            int registrySize = Block.BLOCK_STATE_REGISTRY.size();
            boolean[] hidden = new boolean[registrySize];
            boolean any = false;
            List<Block> blocks = cfg.hiddenBlocks;
            for (int i = 0, len = blocks.size(); i < len; i++) {
                Block block = blocks.get(i);
                if (block == null) continue;
                for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                    int id = Block.BLOCK_STATE_REGISTRY.getId(state);
                    if (id >= 0 && id < registrySize) {
                        hidden[id] = true;
                        any = true;
                    }
                }
            }
            if (!any) return null;

            BlockState above;
            BlockState below;
            switch (level.getWorld().getEnvironment()) {
                case NETHER -> above = below = Blocks.NETHERRACK.defaultBlockState();
                case THE_END -> above = below = Blocks.END_STONE.defaultBlockState();
                default -> {
                    above = Blocks.STONE.defaultBlockState();
                    below = Blocks.DEEPSLATE.defaultBlockState();
                }
            }
            return new AntiXray(hidden, cfg.maxBlockHeight, above, below);
        }

        public boolean affectsSection(int sectionY) {
            return (sectionY << 4) < maxBlockHeight;
        }

        public int maxLocalY(int sectionY) {
            int local = maxBlockHeight - (sectionY << 4);
            return Math.min(16, Math.max(0, local));
        }

        public BlockState replacement(int sectionY) {
            return sectionY < 0 ? belowZero : aboveZero;
        }

        public boolean isHiddenId(int stateId) {
            return stateId >= 0 && stateId < hidden.length && hidden[stateId];
        }

        public boolean isHidden(BlockState state) {
            return isHiddenId(Block.BLOCK_STATE_REGISTRY.getId(state));
        }
    }
}
