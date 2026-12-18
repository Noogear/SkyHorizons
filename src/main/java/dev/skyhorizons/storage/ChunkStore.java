package dev.skyhorizons.storage;

import net.minecraft.nbt.CompoundTag;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Unified read-only chunk storage contract abstracting Anvil (.mca) and Slime (ASP) worlds.
 * Eliminates {@code if (slime != null) ... else ...} branching in the chunk pipeline.
 */
public interface ChunkStore {
    enum Presence { PRESENT, ABSENT, UNKNOWN }

    Presence presence(int cx, int cz, long nowNs);

    void observe(int cx, int cz, boolean exists, long nowNs);

    boolean isProbing(int cx, int cz);

    CompletableFuture<Optional<CompoundTag>> readAsync(int cx, int cz);
}
