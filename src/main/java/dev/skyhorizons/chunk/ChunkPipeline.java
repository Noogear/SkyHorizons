package dev.skyhorizons.chunk;

import ca.spottedleaf.concurrentutil.util.Priority;
import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.nms.NmsWorldAccess;
import dev.skyhorizons.storage.ChunkStore;
import dev.skyhorizons.synth.ChunkSynthesizer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

/**
 * Multi-stage asynchronous chunk frame acquisition pipeline:
 * live region capture, unified {@link ChunkStore} disk read, Starlight relight recovery,
 * and off-engine {@link ChunkSynthesizer} synthesis.
 */
final class ChunkPipeline {
    static final class ChunkFuture extends CompletableFuture<ChunkFrame> {
        boolean lightPending;
        boolean unsavedLive;
        boolean synthetic;
        boolean cancelled;
        Semaphore lightPermit;
    }

    private final Plugin plugin;
    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final ChunkStore store;
    private final ChunkSynthesizer synthesizer;
    private final Executor workers;
    private final Supplier<Executor> synthWorkers;
    private final Semaphore lightLoads;
    private final BooleanSupplier isClosed;
    private final LongPredicate isStillWatched;

    ChunkPipeline(
        Plugin plugin,
        ServerLevel level,
        ChunkFrameEncoder encoder,
        ChunkStore store,
        ChunkSynthesizer synthesizer,
        Executor workers,
        Supplier<Executor> synthWorkers,
        Semaphore lightLoads,
        BooleanSupplier isClosed,
        LongPredicate isStillWatched
    ) {
        this.plugin = plugin;
        this.level = level;
        this.encoder = encoder;
        this.store = store;
        this.synthesizer = synthesizer;
        this.workers = workers;
        this.synthWorkers = synthWorkers;
        this.lightLoads = lightLoads;
        this.isClosed = isClosed;
        this.isStillWatched = isStillWatched;
    }

    void captureLiveOnRegion(int x, int z, ChunkFuture future) {
        if (isClosed.getAsBoolean() || future.isDone()) return;
        Bukkit.getRegionScheduler().execute(plugin, level.getWorld(), x, z, () -> {
            if (future.isDone()) return;
            try {
                LevelChunk chunk = NmsWorldAccess.getFullChunkIfLoaded(level, x, z);
                if (chunk == null) {
                    future.complete(null);
                } else if (!chunk.isLightCorrect()) {
                    future.lightPending = true;
                    future.complete(null);
                } else if (ChunkFrameEncoder.allAir(chunk)) {
                    future.complete(encoder.emptyFrame);
                } else {
                    future.unsavedLive = chunk.isUnsaved();
                    var snapshot = encoder.captureLive(chunk, x, z);
                    encode(future, () -> encoder.packLive(x, z, snapshot));
                }
            } catch (RuntimeException | LinkageError e) {
                future.completeExceptionally(e);
            }
        });
    }

    void readFromStore(int x, int z, ChunkFuture future) {
        if (isClosed.getAsBoolean() || future.isDone()) return;
        store.readAsync(x, z).whenComplete((optTag, error) -> {
            if (isClosed.getAsBoolean() || future.isDone()) return;
            if (error != null) {
                future.completeExceptionally(error);
            } else if (optTag == null || optTag.isEmpty()) {
                dispatchAbsent(x, z, future);
            } else {
                encodeDiskOrRelight(x, z, optTag.get(), future);
            }
        });
    }

    void dispatchAbsent(int x, int z, ChunkFuture future) {
        ChunkFrame fast = synthesizer.trySynthesizeFast(x, z);
        if (fast != null) {
            future.synthetic = fast != encoder.emptyFrame;
            future.complete(fast);
        } else {
            synthesizeAsync(x, z, future);
        }
    }

    void synthesizeAsync(int x, int z, ChunkFuture future) {
        if (isClosed.getAsBoolean() || future.isDone()) return;
        if (!synthesizer.isActive()) {
            future.complete(encoder.emptyFrame);
            return;
        }
        future.synthetic = true;
        Executor exec = synthWorkers.get();
        if (exec == null) {
            future.complete(encoder.emptyFrame);
            return;
        }
        long pos = ChunkKeys.pack(x, z);
        try {
            exec.execute(() -> {
                if (isClosed.getAsBoolean() || future.isDone()) return;
                if (!synthesizer.isActive()) {
                    future.complete(encoder.emptyFrame);
                    return;
                }
                if (!isStillWatched.test(pos)) {
                    future.cancelled = true;
                    future.complete(null);
                    return;
                }
                try {
                    future.complete(synthesizer.synthesize(x, z));
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException e) {
            future.complete(null);
        }
    }

    void encode(CompletableFuture<ChunkFrame> future, Supplier<ChunkFrame> work) {
        if (future.isDone()) return;
        try {
            future.completeAsync(work, workers);
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
    }

    static void releaseLightPermit(ChunkFuture future) {
        Semaphore sem;
        synchronized (future) {
            sem = future.lightPermit;
            future.lightPermit = null;
        }
        if (sem != null) sem.release();
    }

    private void encodeDiskOrRelight(int x, int z, CompoundTag tag, ChunkFuture future) {
        if (isClosed.getAsBoolean() || future.isDone()) return;
        try {
            workers.execute(() -> {
                if (isClosed.getAsBoolean() || future.isDone()) return;
                try {
                    ChunkFrameEncoder.DiskResult res = encoder.encodeDisk(x, z, tag);
                    switch (res.status()) {
                        case OK -> future.complete(res.frame());
                        case NEEDS_RELIGHT -> recoverLight(x, z, future);
                        case UNUSABLE -> future.complete(null);
                    }
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
    }

    private void recoverLight(int x, int z, ChunkFuture future) {
        if (isClosed.getAsBoolean() || future.isDone() || !tryAttachLightPermit(future)) {
            future.lightPending = true;
            future.complete(null);
            return;
        }
        try {
            level.moonrise$getChunkTaskScheduler().scheduleChunkLoad(
                x, z, ChunkStatus.LIGHT, true, Priority.LOWER,
                chunk -> {
                    if (isClosed.getAsBoolean() || future.isDone()) {
                        releaseLightPermit(future);
                        return;
                    }
                    try {
                        if (chunk == null || !chunk.isLightCorrect()) {
                            releaseLightPermit(future);
                            future.lightPending = true;
                            future.complete(null);
                        } else if (chunk instanceof LevelChunk) {
                            releaseLightPermit(future);
                            captureLiveOnRegion(x, z, future);
                        } else if (ChunkFrameEncoder.allAir(chunk)) {
                            releaseLightPermit(future);
                            future.complete(encoder.emptyFrame);
                        } else {
                            var snap = encoder.captureLive(chunk, x, z);
                            releaseLightPermit(future);
                            encode(future, () -> encoder.packLive(x, z, snap));
                        }
                    } catch (RuntimeException | LinkageError e) {
                        releaseLightPermit(future);
                        future.completeExceptionally(e);
                    }
                }
            );
        } catch (RuntimeException | LinkageError e) {
            releaseLightPermit(future);
            future.completeExceptionally(e);
        }
    }

    private boolean tryAttachLightPermit(ChunkFuture future) {
        if (!lightLoads.tryAcquire()) return false;
        synchronized (future) {
            if (future.isDone() || isClosed.getAsBoolean()) {
                lightLoads.release();
                return false;
            }
            future.lightPermit = lightLoads;
            return true;
        }
    }
}
