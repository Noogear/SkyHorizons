package dev.skyhorizons.codec;

import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.nms.NmsBridge;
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
 * Block-entity stripping and volatile NBT normalization rules for distant chunk encoding.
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
            byte action = ACTION_KEEP;
            if (id.getNamespace().equals("minecraft")) {
                String path = id.getPath();
                if (strip.far() && strip.farBlocks().contains(path)) {
                    action = ACTION_SKIP_LOSSY;
                } else if (strip.logic() && strip.logicBlocks().contains(path)) {
                    action = ACTION_SKIP_LOSSLESS;
                } else if (strip.noTagBlocks().contains(path)) {
                    action = ACTION_EMPTY_TAG;
                }
                if (action != ACTION_KEEP) actionByType.put(type, action);
                Rule rule = new Rule(type, action);
                rulesById.put(id.toString(), rule);
                rulesById.put(path, rule);
            } else {
                rulesById.put(id.toString(), new Rule(type, ACTION_KEEP));
            }
        }
    }

    public static CompoundTag normalizeVolatileNbt(CompoundTag tag) {
        if (tag == null || tag.isEmpty()) return tag;
        if (tag.contains("Delay")) {
            CompoundTag copy = tag.copy();
            copy.remove("Delay");
            return copy;
        }
        return tag;
    }

    public boolean addLive(List<Entry> out, BlockEntity entity) {
        byte action = actionByType.getOrDefault(entity.getType(), ACTION_KEEP);
        if (action >= ACTION_SKIP_LOSSLESS) {
            return action == ACTION_SKIP_LOSSY;
        }
        CompoundTag tag = null;
        if (action == ACTION_KEEP) {
            CompoundTag raw = entity.sanitizeSentNbt(NmsBridge.INSTANCE.blockEntityUpdateTag(entity, registries));
            if (raw != null && !raw.isEmpty()) {
                raw = normalizeVolatileNbt(raw);
                if (raw != null && !raw.isEmpty()) tag = raw;
            }
        }
        out.add(new Entry(entity.getBlockPos().immutable(), entity.getType(), tag));
        return false;
    }

    public boolean addFromNbt(List<Entry> out, BlockPos pos, BlockState state, CompoundTag beTag) {
        String id = beTag.getStringOr("id", "");
        if (id.isEmpty()) return false;
        Rule rule = rulesById.get(id);
        if (rule == null) return false;
        if (rule.action >= ACTION_SKIP_LOSSLESS) {
            return rule.action == ACTION_SKIP_LOSSY;
        }
        if (!rule.type.isValid(state)) return false;
        if (rule.action == ACTION_EMPTY_TAG) {
            out.add(new Entry(pos.immutable(), rule.type, null));
            return false;
        }
        try {
            BlockEntity loaded = NmsBridge.INSTANCE.loadBlockEntity(pos, state, beTag, registries);
            if (loaded != null) {
                return addLive(out, loaded);
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }
}
