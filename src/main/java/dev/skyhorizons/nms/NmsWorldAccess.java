package dev.skyhorizons.nms;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;

/**
 * Isolates all Moonrise / Starlight internals and low-level Chunk/BlockEntity handles in L1 {@code nms}.
 */
public final class NmsWorldAccess {
    public static final int STARLIGHT_LIGHT_VERSION = SaveUtil.getLightVersion();

    private static final VarHandle CHUNK_UNSAVED = ReflectionKit.findPrivateField(
        ChunkAccess.class, boolean.class, "unsaved", "isUnsaved");
    @SuppressWarnings("rawtypes")
    private static final VarHandle CONTAINER_STRATEGY = ReflectionKit.findPrivateField(
        PalettedContainer.class, Strategy.class, "strategy");

    private static final MethodHandle BLOCK_ENTITY_LOAD = resolveBlockEntityHandle("loadStatic",
        MethodType.methodType(BlockEntity.class, BlockPos.class, BlockState.class, CompoundTag.class, RegistryAccess.class), true);
    private static final MethodHandle BLOCK_ENTITY_UPDATE = resolveBlockEntityHandle("getUpdateTag",
        MethodType.methodType(CompoundTag.class, RegistryAccess.class), false);

    private NmsWorldAccess() {}

    /** Lock-free Moonrise chunk lookup; returns null if chunk is not currently loaded at FULL status. */
    public static LevelChunk getFullChunkIfLoaded(ServerLevel level, int cx, int cz) {
        return level.moonrise$getFullChunkIfLoaded(cx, cz);
    }

    public static SWMRNibbleArray[] skyNibbles(ChunkAccess chunk) {
        return chunk.starlight$getSkyNibbles();
    }

    public static SWMRNibbleArray[] blockNibbles(ChunkAccess chunk) {
        return chunk.starlight$getBlockNibbles();
    }

    public static DataLayer toVanillaNibble(DataLayer data, int starlightState) {
        if (starlightState < 0) return data;
        try {
            return new SWMRNibbleArray(data == null ? null : data.getData(), starlightState).toVanillaNibble();
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return null;
        }
    }

    public static boolean isChunkCleanOnDisk(ChunkAccess chunk) {
        if (CHUNK_UNSAVED == null || chunk == null || !chunk.isLightCorrect()) return false;
        try {
            return !(boolean) CHUNK_UNSAVED.get(chunk);
        } catch (Throwable t) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public static Strategy<BlockState> blockStateStrategy(PalettedContainer<BlockState> container) {
        if (CONTAINER_STRATEGY == null) {
            throw new IllegalStateException("Cannot resolve PalettedContainer.strategy");
        }
        return (Strategy<BlockState>) CONTAINER_STRATEGY.get(container);
    }

    public static BlockEntity loadBlockEntity(BlockPos pos, BlockState state, CompoundTag tag, RegistryAccess registries) {
        try {
            return (BlockEntity) BLOCK_ENTITY_LOAD.invokeExact(pos, state, tag, registries);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot load block entity", t);
        }
    }

    public static CompoundTag blockEntityUpdateTag(BlockEntity entity, RegistryAccess registries) {
        try {
            return (CompoundTag) BLOCK_ENTITY_UPDATE.invokeExact(entity, registries);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot read block entity update tag", t);
        }
    }

    private static MethodHandle resolveBlockEntityHandle(String name, MethodType type, boolean isStatic) {
        var lookup = MethodHandles.publicLookup();
        for (Class<?> provider : new Class<?>[]{HolderGetter.Provider.class, HolderLookup.Provider.class}) {
            MethodType sig = type.changeParameterType(type.parameterCount() - 1, provider);
            try {
                return isStatic
                    ? lookup.findStatic(BlockEntity.class, name, sig).asType(type)
                    : lookup.findVirtual(BlockEntity.class, name, sig).asType(type.insertParameterTypes(0, BlockEntity.class));
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
        }
        throw new IllegalStateException("Cannot resolve BlockEntity." + name);
    }
}
