package dev.skyhorizons.chunk;

import net.minecraft.util.BitStorage;
import net.minecraft.server.level.ServerLevel;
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
        final int[] unpacked = new int[4096];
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
        return (compactInternal(section, sectionY, antiXray) & 2) != 0;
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
            if (!checkXray) return 0;
            BlockState sole = origPal.valueFor(0);
            if (!antiXray.isHidden(sole)) return 0;
            BlockState rep = antiXray.replacement(sectionY);
            if (rep == sole) return 0;
            int maxLocalY = antiXray.maxLocalY(sectionY);
            var strategy = strategyOf(states);
            if (maxLocalY >= 16) {
                states.data = new PalettedContainer<>(rep, strategy).data;
                return 3;
            }
            // Section straddles maxBlockHeight: replace blocks below maxLocalY only.
            var fresh = new PalettedContainer<>(sole, strategy);
            int repId = fresh.onResize(4, rep);
            int soleId = fresh.data.palette().idFor(sole, fresh);
            BitStorage freshStorage = fresh.data.storage();
            int cutoff = maxLocalY << 8; // y * 256 in yzx layout
            for (int i = 0; i < cutoff; i++) freshStorage.set(i, repId);
            if (soleId != 0) {
                for (int i = cutoff; i < 4096; i++) freshStorage.set(i, soleId);
            }
            states.data = fresh.data;
            return 3;
        }

        if (origPal instanceof GlobalPalette<?>) {
            if (!checkXray) return 0;
            return obfuscateGlobal(states, storage, sectionY, antiXray) ? 2 : 0;
        }

        int origSize = origPal.getSize();
        if (origSize <= 1) return 0;

        Buffers buf = BUFFERS.get();
        buf.ensure(origSize + 1);

        boolean anyHiddenSlot = false;
        boolean[] hiddenSlots = buf.hiddenSlots;
        BlockState replacement = null;
        int replacementSlot = -1;
        if (checkXray) {
            replacement = antiXray.replacement(sectionY);
            for (int i = 0; i < origSize; i++) {
                BlockState state = origPal.valueFor(i);
                if (state == replacement) replacementSlot = i;
                boolean hide = state != replacement && antiXray.isHidden(state);
                hiddenSlots[i] = hide;
                anyHiddenSlot |= hide;
            }
        }

        int[] unpacked = buf.unpacked;
        int[] counts = buf.counts;
        int totalSlots = anyHiddenSlot && replacementSlot < 0 ? origSize + 1 : origSize;
        if (anyHiddenSlot && replacementSlot < 0) replacementSlot = origSize;
        Arrays.fill(counts, 0, totalSlots, 0);
        storage.unpack(unpacked);

        boolean obfuscated = false;
        if (anyHiddenSlot) {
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
            for (int i = cutoff; i < 4096; i++) {
                int id = unpacked[i];
                if (id >= 0 && id < origSize) counts[id]++;
            }
        } else {
            for (int i = 0; i < 4096; i++) {
                int id = unpacked[i];
                if (id >= 0 && id < origSize) counts[id]++;
            }
        }

        int active = 0;
        int maxCount = 0;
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
        if (!obfuscated && targetBits >= currentBits && active == origSize && !dominantNotZero) return 0;

        var strategy = strategyOf(states);
        if (active <= 1) {
            int soleSlot = active == 0 ? 0 : order[0];
            BlockState sole = soleSlot == origSize ? replacement : origPal.valueFor(soleSlot);
            states.data = new PalettedContainer<>(sole, strategy).data;
            return obfuscated ? 3 : 1;
        }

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

        BlockState top = order[0] == origSize ? replacement : origPal.valueFor(order[0]);
        BlockState second = order[1] == origSize ? replacement : origPal.valueFor(order[1]);
        var fresh = new PalettedContainer<>(top, strategy);
        int[] remap = buf.remap;
        remap[order[1]] = fresh.onResize(targetBits, second);
        Palette<BlockState> finalPal = fresh.data.palette();
        remap[order[0]] = finalPal.idFor(top, fresh);
        for (int i = 2; i < active; i++) {
            int oldSlot = order[i];
            BlockState state = oldSlot == origSize ? replacement : origPal.valueFor(oldSlot);
            remap[oldSlot] = finalPal.idFor(state, fresh);
        }

        BitStorage finalStorage = fresh.data.storage();
        int topId = remap[order[0]];
        if (topId == 0) {
            for (int i = 0; i < 4096; i++) {
                int nid = remap[unpacked[i]];
                if (nid != 0) finalStorage.set(i, nid);
            }
        } else {
            for (int i = 0; i < 4096; i++) finalStorage.set(i, remap[unpacked[i]]);
        }
        states.data = fresh.data;
        return obfuscated ? 3 : 1;
    }

    private static boolean obfuscateGlobal(PalettedContainer<BlockState> states, BitStorage storage,
                                           int sectionY, AntiXray antiXray) {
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
