package dev.skyhorizons;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

// Lightweight per-world distant-chunk Anti-Xray mask built from Paper's world anti-xray config.
// Uses HIDE-style base-block replacement so distant ores are concealed without inflating palette entropy.
final class HorizonAntiXray {
    private final boolean[] hidden;
    private final int maxBlockHeight;
    private final BlockState aboveZero;
    private final BlockState belowZero;

    HorizonAntiXray(boolean[] hidden, int maxBlockHeight, BlockState aboveZero, BlockState belowZero) {
        this.hidden = hidden;
        this.maxBlockHeight = maxBlockHeight;
        this.aboveZero = aboveZero;
        this.belowZero = belowZero;
    }

    static HorizonAntiXray fromLevel(ServerLevel level) {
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
        return new HorizonAntiXray(hidden, cfg.maxBlockHeight, above, below);
    }

    boolean affectsSection(int sectionY) {
        return (sectionY << 4) < maxBlockHeight;
    }

    int maxLocalY(int sectionY) {
        int local = maxBlockHeight - (sectionY << 4);
        return Math.min(16, Math.max(0, local));
    }

    BlockState replacement(int sectionY) {
        return sectionY < 0 ? belowZero : aboveZero;
    }

    boolean isHiddenId(int stateId) {
        return stateId >= 0 && stateId < hidden.length && hidden[stateId];
    }

    boolean isHidden(BlockState state) {
        return isHiddenId(Block.BLOCK_STATE_REGISTRY.getId(state));
    }
}
