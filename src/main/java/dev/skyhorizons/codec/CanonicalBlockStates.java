package dev.skyhorizons.codec;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Visually-lossless canonical {@link BlockState} folding for distant synthetic chunks.
 * Collapses non-visual simulation properties (e.g. {@code LeavesBlock.DISTANCE=1..7},
 * {@code PERSISTENT}, {@code SugarCaneBlock.AGE}, {@code CactusBlock.AGE}) into a single
 * visually identical canonical state so section palettes stay within 4 bits and compress much better.
 */
public final class CanonicalBlockStates {
    private static volatile BlockState[] table;

    private CanonicalBlockStates() {}

    /**
     * Returns a visually identical canonical state for distant synthetic rendering,
     * or {@code state} unchanged if no folding applies.
     */
    public static BlockState canonicalize(BlockState state) {
        if (state == null) return null;
        int id = Block.getId(state);
        if (id < 0) return state;
        BlockState[] t = table;
        if (t == null || id >= t.length) {
            t = ensureTable(id);
            if (id >= t.length) return computeCanonical(state);
        }
        BlockState mapped = t[id];
        if (mapped != null) return mapped;
        mapped = computeCanonical(state);
        t[id] = mapped;
        return mapped;
    }

    /**
     * Pure non-cached check useful in unit tests or pre-warming.
     */
    static BlockState computeCanonical(BlockState state) {
        Block block = state.getBlock();
        if (block instanceof LeavesBlock) {
            BlockState folded = state;
            if (folded.getValue(LeavesBlock.DISTANCE) != LeavesBlock.DECAY_DISTANCE) {
                folded = folded.setValue(LeavesBlock.DISTANCE, LeavesBlock.DECAY_DISTANCE);
            }
            if (!folded.getValue(LeavesBlock.PERSISTENT)) {
                folded = folded.setValue(LeavesBlock.PERSISTENT, Boolean.TRUE);
            }
            return folded;
        }
        if (block instanceof SugarCaneBlock) {
            return state.getValue(SugarCaneBlock.AGE) == 0 ? state : state.setValue(SugarCaneBlock.AGE, 0);
        }
        if (block instanceof CactusBlock) {
            return state.getValue(CactusBlock.AGE) == 0 ? state : state.setValue(CactusBlock.AGE, 0);
        }
        return state;
    }

    private static synchronized BlockState[] ensureTable(int neededId) {
        int regSize = Math.max(neededId + 1, Block.BLOCK_STATE_REGISTRY.size());
        BlockState[] cur = table;
        if (cur != null && cur.length >= regSize) return cur;
        BlockState[] next = new BlockState[regSize];
        if (cur != null) System.arraycopy(cur, 0, next, 0, cur.length);
        table = next;
        return next;
    }
}
