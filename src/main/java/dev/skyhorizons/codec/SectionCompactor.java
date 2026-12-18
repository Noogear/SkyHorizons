package dev.skyhorizons.codec;

import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.AntiXrayEngine;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.Arrays;

/**
 * Losslessly compacts fragmented block-state palettes on copied/offline sections for smaller packets,
 * and optionally applies distant-chunk Anti-Xray hiding in the same zero-allocation pass.
 */
public final class SectionCompactor {
    private static final int SECTION_VOLUME = 4096, WORDS_4BIT = 256, SLOTS_4BIT = 16;
    private static final ScratchPool<Buffers> BUFFERS = ScratchPool.of(Buffers::new);

    private static final class Buffers {
        final int[] unpacked = new int[SECTION_VOLUME];
        int[] counts = new int[256], order = new int[256], remap = new int[256];
        boolean[] hiddenSlots = new boolean[256];

        void ensure(int size) {
            if (counts.length < size) {
                counts = new int[size]; order = new int[size]; remap = new int[size]; hiddenSlots = new boolean[size];
            }
        }
    }

    public static boolean compactAndObfuscate(LevelChunkSection section, int sectionY, AntiXrayEngine antiXray) {
        if (section == null || section.hasOnlyAir()) return false;
        PalettedContainer<BlockState> states = section.getStates();
        var data = states.data;
        BitStorage storage = data.storage();
        int currentBits = storage.getBits();
        Palette<BlockState> origPal = data.palette();
        boolean checkXray = antiXray != null && antiXray.affectsSection(sectionY);

        if (currentBits == 0) return checkXray && obfuscateSingleValue(states, origPal.valueFor(0), sectionY, antiXray);
        if (origPal instanceof GlobalPalette<?>) return checkXray && obfuscateGlobal(storage, sectionY, antiXray);

        int origSize = origPal.getSize();
        if (origSize <= 1) return false;
        Object[] palArr = NmsBridge.INSTANCE.fastPalette(data);

        Buffers buf = BUFFERS.get();
        buf.ensure(Math.max(SLOTS_4BIT, origSize + 1));
        BlockState replacement = null;
        int replacementSlot = -1;
        boolean anyHiddenSlot = false;
        if (checkXray) {
            replacement = antiXray.replacement(sectionY);
            for (int i = 0; i < origSize; i++) {
                BlockState state = fastValue(i, palArr, origPal);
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

        int active = 0, maxCount = 0;
        int[] counts = buf.counts, order = buf.order;
        for (int i = 0; i < totalSlots; i++) {
            int c = counts[i];
            if (c > 0) { order[active++] = i; if (c > maxCount) maxCount = c; }
        }

        int targetBits = active <= 1 ? 0 : Math.max(4, 32 - Integer.numberOfLeadingZeros(active - 1));
        if (!obfuscated && targetBits >= currentBits && active == origSize && !(maxCount >= 2048 && counts[0] < maxCount)) {
            return false;
        }

        var strategy = NmsBridge.blockStateStrategy(states);
        if (active <= 1) {
            BlockState sole = slotState(active == 0 ? 0 : order[0], origSize, palArr, origPal, replacement);
            states.data = new PalettedContainer<>(sole, strategy).data;
            return obfuscated;
        }

        for (int i = 1; i < active; i++) {
            int key = order[i], keyCount = counts[key], j = i - 1;
            while (j >= 0 && counts[order[j]] < keyCount) { order[j + 1] = order[j]; j--; }
            order[j + 1] = key;
        }

        BlockState top = slotState(order[0], origSize, palArr, origPal, replacement);
        BlockState second = slotState(order[1], origSize, palArr, origPal, replacement);
        var fresh = new PalettedContainer<>(top, strategy);
        int[] remap = buf.remap;
        remap[order[1]] = fresh.onResize(targetBits, second);
        Palette<BlockState> finalPal = fresh.data.palette();
        remap[order[0]] = finalPal.idFor(top, fresh);
        for (int i = 2; i < active; i++) {
            int oldSlot = order[i];
            remap[oldSlot] = finalPal.idFor(slotState(oldSlot, origSize, palArr, origPal, replacement), fresh);
        }

        BitStorage dst = fresh.data.storage();
        if (direct4Bit && BitWords.isRaw4Bit(dst, targetBits)) {
            BitWords.remap4Bit(storage.getRaw(), dst.getRaw(), origSize, remap);
        } else {
            if (direct4Bit) storage.unpack(buf.unpacked);
            BitWords.packRemapped(dst, targetBits, buf.unpacked, remap);
        }
        states.data = fresh.data;
        return obfuscated;
    }

    /**
     * Single-pass lossless palette compaction for synthetic sections, optionally flattening
     * buried opaque non-emitting blocks strictly below {@code occludeTopY[col]} to {@code filler}
     * in the same zero-allocation pass. Pass {@code occludeTopY == null} for pure compaction.
     */
    public static void compactSynthetic(
        LevelChunkSection section, int secBottomY, int[] occludeTopY, int maxOccludeY, BlockState filler
    ) {
        if (section == null || section.hasOnlyAir()) return;
        PalettedContainer<BlockState> states = section.getStates();
        var data = states.data;
        BitStorage storage = data.storage();
        int currentBits = storage.getBits();
        Palette<BlockState> origPal = data.palette();
        if (currentBits == 0 || origPal instanceof GlobalPalette<?>) return;

        int origSize = origPal.getSize();
        if (origSize <= 1) return;
        Object[] palArr = NmsBridge.INSTANCE.fastPalette(data);

        Buffers buf = BUFFERS.get();
        buf.ensure(Math.max(SLOTS_4BIT, origSize + 1));

        boolean doOcclude = occludeTopY != null && filler != null && secBottomY < maxOccludeY;
        int fillerSlot = -1;
        boolean anyOccludable = false;
        if (doOcclude) {
            for (int i = 0; i < origSize; i++) {
                BlockState st = fastValue(i, palArr, origPal);
                if (st == filler) {
                    fillerSlot = i;
                    buf.hiddenSlots[i] = false;
                } else {
                    boolean occ = !st.isAir() && st.canOcclude()
                        && !NmsBridge.INSTANCE.isConditionallyFullOpaque(st)
                        && st.getLightEmission() == 0;
                    buf.hiddenSlots[i] = occ;
                    anyOccludable |= occ;
                }
            }
            if (!anyOccludable) doOcclude = false;
        }

        int totalSlots = doOcclude && fillerSlot < 0 ? origSize + 1 : origSize;
        if (doOcclude && fillerSlot < 0) fillerSlot = origSize;

        boolean direct4Bit = !doOcclude && BitWords.isRaw4Bit(storage, currentBits);
        boolean modified = false;
        int[] counts = buf.counts;
        if (direct4Bit) {
            Arrays.fill(counts, 0, SLOTS_4BIT, 0);
            BitWords.count4Bit(storage.getRaw(), counts);
        } else {
            Arrays.fill(counts, 0, totalSlots, 0);
            int[] unpacked = buf.unpacked;
            storage.unpack(unpacked);
            if (!doOcclude) {
                for (int i = 0; i < SECTION_VOLUME; i++) {
                    int id = unpacked[i];
                    if (id >= 0 && id < origSize) counts[id]++;
                }
            } else {
                boolean[] occSlots = buf.hiddenSlots;
                int occludeLayers = Math.min(16, maxOccludeY - secBottomY);
                for (int ly = 0; ly < occludeLayers; ly++) {
                    int y = secBottomY + ly;
                    int rowBase = ly << 8;
                    // z = 0 border row (count only)
                    for (int x = 0; x < 16; x++) counts[unpacked[rowBase | x]]++;
                    // Interior z = 1..14
                    for (int z = 1; z < 15; z++) {
                        int zBase = rowBase | (z << 4);
                        counts[unpacked[zBase]]++;
                        int colBase = z << 4;
                        for (int x = 1; x < 15; x++) {
                            int idx = zBase | x;
                            int id = unpacked[idx];
                            if (y < occludeTopY[colBase | x] && occSlots[id]) {
                                unpacked[idx] = fillerSlot;
                                counts[fillerSlot]++;
                                modified = true;
                            } else {
                                counts[id]++;
                            }
                        }
                        counts[unpacked[zBase | 15]]++;
                    }
                    // z = 15 border row (count only)
                    int lastRow = rowBase | 240;
                    for (int x = 0; x < 16; x++) counts[unpacked[lastRow | x]]++;
                }
                for (int i = occludeLayers << 8; i < SECTION_VOLUME; i++) {
                    counts[unpacked[i]]++;
                }
            }
        }

        int active = 0, maxCount = 0;
        int[] order = buf.order;
        for (int i = 0; i < totalSlots; i++) {
            int c = counts[i];
            if (c > 0) { order[active++] = i; if (c > maxCount) maxCount = c; }
        }

        int targetBits = active <= 1 ? 0 : Math.max(4, 32 - Integer.numberOfLeadingZeros(active - 1));
        if (!modified && targetBits >= currentBits && active == origSize && !(maxCount >= 2048 && counts[0] < maxCount)) {
            return;
        }

        var strategy = NmsBridge.blockStateStrategy(states);
        if (active <= 1) {
            BlockState sole = slotState(active == 0 ? 0 : order[0], origSize, palArr, origPal, filler);
            states.data = new PalettedContainer<>(sole, strategy).data;
            return;
        }

        for (int i = 1; i < active; i++) {
            int key = order[i], keyCount = counts[key], j = i - 1;
            while (j >= 0 && counts[order[j]] < keyCount) { order[j + 1] = order[j]; j--; }
            order[j + 1] = key;
        }

        BlockState top = slotState(order[0], origSize, palArr, origPal, filler);
        BlockState second = slotState(order[1], origSize, palArr, origPal, filler);
        var fresh = new PalettedContainer<>(top, strategy);
        int[] remap = buf.remap;
        remap[order[1]] = fresh.onResize(targetBits, second);
        Palette<BlockState> finalPal = fresh.data.palette();
        remap[order[0]] = finalPal.idFor(top, fresh);
        for (int i = 2; i < active; i++) {
            int oldSlot = order[i];
            remap[oldSlot] = finalPal.idFor(slotState(oldSlot, origSize, palArr, origPal, filler), fresh);
        }

        BitStorage dst = fresh.data.storage();
        if (direct4Bit && BitWords.isRaw4Bit(dst, targetBits)) {
            BitWords.remap4Bit(storage.getRaw(), dst.getRaw(), origSize, remap);
        } else {
            if (direct4Bit) storage.unpack(buf.unpacked);
            BitWords.packRemapped(dst, targetBits, buf.unpacked, remap);
        }
        states.data = fresh.data;
    }

    private static BlockState fastValue(int slot, Object[] palArr, Palette<BlockState> origPal) {
        if (palArr != null && slot < palArr.length) {
            Object v = palArr[slot];
            if (v != null) return (BlockState) v;
        }
        return origPal.valueFor(slot);
    }

    private static BlockState slotState(
        int slot, int origSize, Object[] palArr, Palette<BlockState> origPal, BlockState replacement
    ) {
        return slot == origSize ? replacement : fastValue(slot, palArr, origPal);
    }

    private static boolean obfuscateSingleValue(PalettedContainer<BlockState> states, BlockState sole,
                                                int sectionY, AntiXrayEngine antiXray) {
        if (!antiXray.isHidden(sole)) return false;
        BlockState rep = antiXray.replacement(sectionY);
        if (rep == sole) return false;
        int maxLocalY = antiXray.maxLocalY(sectionY);
        var strategy = NmsBridge.blockStateStrategy(states);
        if (maxLocalY >= 16) {
            states.data = new PalettedContainer<>(rep, strategy).data;
            return true;
        }
        var fresh = new PalettedContainer<>(sole, strategy);
        int repId = fresh.onResize(4, rep), soleId = fresh.data.palette().idFor(sole, fresh);
        BitStorage fs = fresh.data.storage();
        int cutoff = maxLocalY << 8;
        for (int i = 0; i < cutoff; i++) fs.set(i, repId);
        if (soleId != 0) for (int i = cutoff; i < SECTION_VOLUME; i++) fs.set(i, soleId);
        states.data = fresh.data;
        return true;
    }

    private static boolean unpackAndCount(BitStorage storage, int[] unpacked, int[] counts, int origSize, int totalSlots,
                                          boolean anyHiddenSlot, boolean[] hiddenSlots, int replacementSlot,
                                          AntiXrayEngine antiXray, int sectionY) {
        Arrays.fill(counts, 0, totalSlots, 0);
        storage.unpack(unpacked);
        int cutoff = anyHiddenSlot ? (antiXray.maxLocalY(sectionY) << 8) : 0;
        boolean obfuscated = false;
        for (int i = 0; i < cutoff; i++) {
            int id = unpacked[i];
            if (id >= 0 && id < origSize) {
                if (hiddenSlots[id]) { unpacked[i] = replacementSlot; counts[replacementSlot]++; obfuscated = true; }
                else counts[id]++;
            }
        }
        for (int i = cutoff; i < SECTION_VOLUME; i++) {
            int id = unpacked[i];
            if (id >= 0 && id < origSize) counts[id]++;
        }
        return obfuscated;
    }

    static final class BitWords {
        private BitWords() {}

        static boolean isRaw4Bit(BitStorage storage, int bits) { return bits == 4 && storage.getRaw().length == WORDS_4BIT; }

        static void count4Bit(long[] srcRaw, int[] counts) {
            for (int w = 0; w < WORDS_4BIT; w++) {
                long word = srcRaw[w];
                for (int sh = 0; sh < 64; sh += 4) counts[(int) ((word >>> sh) & 0xFL)]++;
            }
        }

        static void remap4Bit(long[] srcRaw, long[] dstRaw, int origSize, int[] remap) {
            if (origSize < SLOTS_4BIT) Arrays.fill(remap, origSize, SLOTS_4BIT, 0);
            for (int w = 0; w < WORDS_4BIT; w++) {
                long word = srcRaw[w], out = 0L;
                for (int sh = 0; sh < 64; sh += 4) out |= ((long) remap[(int) ((word >>> sh) & 0xFL)]) << sh;
                dstRaw[w] = out;
            }
        }

        static void packRemapped(BitStorage dst, int bits, int[] unpacked, int[] remap) {
            long[] raw = dst.getRaw();
            if (bits == 4 && raw.length == WORDS_4BIT) {
                for (int w = 0, i = 0; w < WORDS_4BIT; w++, i += SLOTS_4BIT) {
                    long out = 0L;
                    for (int k = 0; k < SLOTS_4BIT; k++) out |= ((long) remap[unpacked[i + k]]) << (k << 2);
                    raw[w] = out;
                }
                return;
            }
            int valuesPerLong = 64 / bits;
            int fullWords = SECTION_VOLUME / valuesPerLong;
            if (raw.length == fullWords + (SECTION_VOLUME % valuesPerLong == 0 ? 0 : 1)) {
                int idx = 0;
                for (int w = 0; w < raw.length; w++) {
                    long word = 0L;
                    int end = Math.min(SECTION_VOLUME, idx + valuesPerLong);
                    for (int sh = 0; idx < end; sh += bits) word |= ((long) remap[unpacked[idx++]]) << sh;
                    raw[w] = word;
                }
                return;
            }
            for (int i = 0; i < SECTION_VOLUME; i++) dst.set(i, remap[unpacked[i]]);
        }
    }

    private static boolean obfuscateGlobal(BitStorage storage, int sectionY, AntiXrayEngine antiXray) {
        int repId = Block.BLOCK_STATE_REGISTRY.getId(antiXray.replacement(sectionY));
        if (repId < 0) return false;
        int cutoff = antiXray.maxLocalY(sectionY) << 8;
        int[] unpacked = BUFFERS.get().unpacked;
        storage.unpack(unpacked);
        boolean modified = false;
        for (int i = 0; i < cutoff; i++) {
            int id = unpacked[i];
            if (id != repId && antiXray.isHiddenId(id)) { storage.set(i, repId); modified = true; }
        }
        return modified;
    }
}
