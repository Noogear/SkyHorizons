package dev.skyhorizons.storage;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongConsumer;

/**
 * Standard Anvil (.mca) read-only chunk store backed by Paper's async ChunkMap reader + {@link RegionPresenceIndex}.
 */
public final class AnvilChunkStore implements ChunkStore {
    private final ServerLevel level;
    private final RegionPresenceIndex presenceIndex;

    public AnvilChunkStore(ServerLevel level, Path regionDir, Executor io, LongConsumer onNewlySaved) {
        this.level = level;
        this.presenceIndex = new RegionPresenceIndex(regionDir, io, onNewlySaved);
    }

    @Override
    public Presence presence(int cx, int cz, long nowNs) {
        return presenceIndex.get(cx, cz, nowNs);
    }

    @Override
    public void observe(int cx, int cz, boolean exists, long nowNs) {
        presenceIndex.observe(cx, cz, exists, nowNs);
    }

    @Override
    public boolean isProbing(int cx, int cz) {
        return presenceIndex.probing(cx, cz);
    }

    @Override
    public CompletableFuture<Optional<CompoundTag>> readAsync(int cx, int cz) {
        return level.getChunkSource().chunkMap.read(new ChunkPos(cx, cz));
    }
}
