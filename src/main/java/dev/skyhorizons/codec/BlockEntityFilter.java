package dev.skyhorizons.codec;

import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.nms.NmsWorldAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Block-entity stripping and volatile NBT normalization rules extracted from legacy {@code SkyChunkEncoder}.
 */
public final class BlockEntityFilter {
    private static final byte ACTION_KEEP = 0;
    private static final byte ACTION_EMPTY_TAG = 1;
    private static final byte ACTION_SKIP_LOSSLESS = 2;
    private static final byte ACTION_SKIP_LOSSY = 3;

    public record Entry(BlockPos pos, BlockEntityType<?> type, CompoundTag tag) {}

    private record Rule(BlockEntityType<?> type, byte action) {}

    private final Map<String, Rule> rulesById = new HashMap<>();
    private final Map<BlockEntityType<?>, Byte> actionByType = new HashMap<>();
    private final RegistryAccess registries;

    public BlockEntityFilter(RegistryAccess registries, PluginConfig.Strip strip) {
        this.registries = registries;
        for (var entry : BuiltInRegistries.BLOCK_ENTITY_TYPE.entrySet()) {
            Identifier id = entry.getKey().identifier();
            BlockEntityType<?> type = entry.getValue();
            String path = id.getPath();
            byte action = ACTION_KEEP;
            if (strip.logic() && strip.logicBlocks().contains(path)) {
                action = ACTION_SKIP_LOSSLESS;
            } else if (strip.far() && strip.farBlocks().contains(path)) {
                action = ACTION_SKIP_LOSSY;
            } else if (strip.noTagBlocks().contains(path)) {
                action = ACTION_EMPTY_TAG;
            }
            Rule rule = new Rule(type, action);
            rulesById.put(id.toString(), rule);
            rulesById.put(path, rule);
            actionByType.put(type, action);
        }
    }

    public static boolean shouldStrip(String name, PluginConfig.Strip strip) {
        if (name == null) return false;
        String path = name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
        return (strip.logic() && strip.logicBlocks().contains(path))
            || (strip.far() && strip.farBlocks().contains(path));
    }

    public static CompoundTag normalizeVolatileNbt(CompoundTag tag) {
        if (tag == null || tag.isEmpty()) return tag;
        if (tag.contains("LootTable") || tag.contains("LootTableSeed")) {
            CompoundTag copy = tag.copy();
            copy.remove("LootTable");
            copy.remove("LootTableSeed");
            return copy;
        }
        return tag;
    }

    public void addLive(List<Entry> out, BlockEntity entity) {
        byte action = actionByType.getOrDefault(entity.getType(), ACTION_KEEP);
        if (action == ACTION_SKIP_LOSSLESS || action == ACTION_SKIP_LOSSY) return;
        CompoundTag tag = action == ACTION_EMPTY_TAG
            ? new CompoundTag()
            : normalizeVolatileNbt(NmsWorldAccess.blockEntityUpdateTag(entity, registries));
        out.add(new Entry(entity.getBlockPos(), entity.getType(), tag));
    }

    public void addFromNbt(List<Entry> out, BlockPos pos, BlockState state, CompoundTag beTag) {
        String id = beTag.getStringOr("id", "");
        if (id.isEmpty()) return;
        Rule rule = rulesById.get(id);
        if (rule == null) return;
        if (rule.action == ACTION_SKIP_LOSSLESS || rule.action == ACTION_SKIP_LOSSY) return;
        if (rule.action == ACTION_EMPTY_TAG) {
            out.add(new Entry(pos, rule.type, new CompoundTag()));
            return;
        }
        try {
            BlockEntity loaded = NmsWorldAccess.loadBlockEntity(pos, state, beTag, registries);
            if (loaded != null) {
                CompoundTag update = normalizeVolatileNbt(NmsWorldAccess.blockEntityUpdateTag(loaded, registries));
                out.add(new Entry(pos, rule.type, update));
            }
        } catch (RuntimeException ignored) {
        }
    }
}
