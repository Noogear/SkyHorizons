package dev.skyhorizons.storage;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongConsumer;

/**
 * Region-backed read-only chunk store using Moonrise's {@link Priority#LOW} async IO channel
 * (transparently supporting Paper/Folia Anvil {@code .mca} and Leaf {@code .linear} / {@code .b_linear})
 * paired with {@link RegionPresenceIndex}.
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
        CompletableFuture<Optional<CompoundTag>> future = new CompletableFuture<>();
        MoonriseRegionFileIO.loadDataAsync(
            level, cx, cz, MoonriseRegionFileIO.RegionFileType.CHUNK_DATA,
            (tag, error) -> {
                if (error != null) future.completeExceptionally(error);
                else future.complete(Optional.ofNullable(tag));
            },
            false, Priority.LOW
        );
        return future;
    }
}
