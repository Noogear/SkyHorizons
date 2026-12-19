package dev.skyhorizons.storage;

import ca.spottedleaf.moonrise.patches.chunk_system.io.ChunkSystemRegionFileStorage;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongConsumer;

/**
 * Region-backed read-only chunk store using {@link NmsBridge#loadChunkDataAsync}
 * (transparently supporting Paper/Folia Anvil {@code .mca} and Leaf {@code .linear} / {@code .b_linear})
 * paired with {@link RegionPresenceIndex}.
 */
public final class AnvilChunkStore implements ChunkStore {
    private final ServerLevel level;
    private final RegionPresenceIndex presenceIndex;
    private final ChunkSystemRegionFileStorage fastStorage;

    public AnvilChunkStore(ServerLevel level, Path regionDir, Executor io, LongConsumer onNewlySaved) {
        this.level = level;
        this.presenceIndex = new RegionPresenceIndex(regionDir, io, onNewlySaved);
        this.fastStorage = NmsBridge.INSTANCE.resolveStandardRegionStorage(level);
    }

    @Override
    public Presence presence(int cx, int cz, long nowNs) {
        Presence obs = presenceIndex.peekObserved(cx, cz, nowNs);
        if (obs != Presence.UNKNOWN) return obs;
        if (fastStorage != null) {
            int probe = NmsBridge.probeStandardRegionStorage(fastStorage, cx, cz);
            if (probe != 0) return probe > 0 ? Presence.PRESENT : Presence.ABSENT;
        }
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
        NmsBridge.INSTANCE.loadChunkDataAsync(level, cx, cz, (tag, error) -> {
            if (error != null) future.completeExceptionally(error);
            else future.complete(Optional.ofNullable(tag));
        });
        return future;
    }
}
