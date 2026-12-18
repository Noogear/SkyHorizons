package dev.skyhorizons.nms;

import io.papermc.paper.configuration.WorldConfiguration;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

/**
 * Paper Anti-Xray configuration snapshot isolated in L1 {@code nms}.
 */
public final class AntiXrayEngine {
    private final boolean[] hidden;
    private final int maxBlockHeight;
    private final BlockState aboveZero;
    private final BlockState belowZero;

    public AntiXrayEngine(boolean[] hidden, int maxBlockHeight, BlockState aboveZero, BlockState belowZero) {
        this.hidden = hidden;
        this.maxBlockHeight = maxBlockHeight;
        this.aboveZero = aboveZero;
        this.belowZero = belowZero;
    }

    public static AntiXrayEngine fromLevel(ServerLevel level) {
        if (level == null) return null;
        WorldConfiguration wc = level.paperConfig();
        if (wc == null || wc.anticheat == null || wc.anticheat.antiXray == null) return null;
        var cfg = wc.anticheat.antiXray;
        if (!cfg.enabled || cfg.hiddenBlocks == null || cfg.hiddenBlocks.isEmpty()) return null;
        if (cfg.maxBlockHeight <= level.getMinY()) return null;

        int stateCount = Block.BLOCK_STATE_REGISTRY.size();
        boolean[] hidden = new boolean[stateCount];
        boolean any = false;
        List<Block> blocks = cfg.hiddenBlocks;
        for (int i = 0, len = blocks.size(); i < len; i++) {
            Block block = blocks.get(i);
            if (block == null) continue;
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                int id = Block.getId(state);
                if (id >= 0 && id < stateCount) {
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
        return new AntiXrayEngine(hidden, cfg.maxBlockHeight, above, below);
    }

    public boolean affectsSection(int sectionY) {
        return (sectionY << 4) < maxBlockHeight;
    }

    public int maxLocalY(int sectionY) {
        return Math.min(16, Math.max(0, maxBlockHeight - (sectionY << 4)));
    }

    public BlockState replacement(int sectionY) {
        return sectionY < 0 ? belowZero : aboveZero;
    }

    public boolean isHiddenId(int stateId) {
        return stateId >= 0 && stateId < hidden.length && hidden[stateId];
    }

    public boolean isHidden(BlockState state) {
        return isHiddenId(Block.getId(state));
    }
}
