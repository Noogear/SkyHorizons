package dev.skyhorizons.chunk;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.DirtyThrottle;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.nms.NmsPlatformInfo;
import dev.skyhorizons.nms.NmsWorldAccess;
import dev.skyhorizons.storage.AnvilChunkStore;
import dev.skyhorizons.storage.ChunkStore;
import dev.skyhorizons.storage.SlimeChunkStore;
import dev.skyhorizons.synth.ChunkSynthesizer;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Per-world horizon chunk service coordinating cache, watchers, delta aggregation,
 * dirty throttling, disk storage, synthesizer, and async chunk pipeline.
 */
public final class WorldChunkService {
    public record SharedDeps(
        Plugin plugin, PluginConfig config, FrameCache cache, HorizonScheduler scheduler,
        Executor ioWorkers, Executor encodeWorkers, Supplier<Executor> synthWorkers,
        Semaphore chunkSlots, Semaphore lightLoads,
        LongAdder dedupedInvalidates, LongAdder synthGenerated, Logger logger
    ) {}

    public static final long RETRY = 30_000_000_000L;
    static final long LIGHT_PENDING_RETRY = 1_000_000_000L;
    static final long INVALIDATE_WINDOW_NS = 50_000_000L;
    static final long DIRTY_THROTTLE_NS = 250_000_000L;
    private static final long CAPTURE_WINDOW_NS = 50_000_000L;
    private static final int FALLBACK_LIVE_CAPTURES = 16;
    private static final CompletableFuture<ChunkFrame> SKIP = CompletableFuture.completedFuture(null);

    public final ServerLevel level;
    public final ChunkFrameEncoder encoder;
    public final int playerTrackingRange;

    private final SharedDeps deps;
    private final FrameCache.SourceTable cacheTable;
    private final WatcherRegistry watchers = new WatcherRegistry();
    private final ChunkStore store;
    private final ChunkSynthesizer synthesizer;
    private final ChunkPipeline pipeline;
    private final DirtyThrottle dirtyThrottle;
    private final DeltaAggregator deltaAggregator;
    private final boolean deltaEnabled;
    private final CompletableFuture<ChunkFrame> airFuture;

    private final Long2ObjectOpenHashMap<CompletableFuture<ChunkFrame>> jobs = new Long2ObjectOpenHashMap<>();
    private final Long2LongOpenHashMap inFlightDirtyDeadline = new Long2LongOpenHashMap();
    private final Long2LongLinkedOpenHashMap retry = new Long2LongLinkedOpenHashMap();
    private final Long2LongOpenHashMap recentInvalidate = new Long2LongOpenHashMap();
    private final Long2LongOpenHashMap recentDirty = new Long2LongOpenHashMap();
    private final LongOpenHashSet knownEmptyLoaded = new LongOpenHashSet();

    {
        inFlightDirtyDeadline.defaultReturnValue(Long.MIN_VALUE);
        retry.defaultReturnValue(Long.MIN_VALUE);
        recentInvalidate.defaultReturnValue(Long.MIN_VALUE);
        recentDirty.defaultReturnValue(Long.MIN_VALUE);
    }

    private volatile long invalidationSeq;
    private long captureWindowStart, lastWarning;
    private int capturesInWindow;
    private boolean warned;
    public volatile boolean closed;

    public WorldChunkService(SharedDeps deps, CraftWorld world) {
        this.deps = deps;
        this.cacheTable = deps.cache().register(this);
        this.level = world.getHandle();
        this.playerTrackingRange = NmsPlatformInfo.playerTrackingRange(level);
        this.encoder = new ChunkFrameEncoder(level, deps.config());
        this.dirtyThrottle = new DirtyThrottle(deps.config().refresh());
        this.deltaEnabled = deps.config().deltaIntervalTicks() > 0 && !encoder.hasAntiXray();
        this.deltaAggregator = new DeltaAggregator(deps.config().deltaMaxBlocks(), DeltaAggregator.DEFAULT_MAX_WINDOWS);
        this.airFuture = CompletableFuture.completedFuture(encoder.emptyFrame);

        ChunkStore slimeStore = SlimeChunkStore.tryOpen(world.getName(), level.getMinSectionY(), level.getSectionsCount(), deps.ioWorkers());
        this.store = slimeStore != null ? slimeStore
            : new AnvilChunkStore(level, world.getWorldPath().resolve("region"), deps.ioWorkers(),
                pos -> submit(() -> invalidate(ChunkKeys.x(pos), ChunkKeys.z(pos), false)));

        var synthCfg = deps.config().terrainSynthesis();
        this.synthesizer = new ChunkSynthesizer(
            level, encoder, synthCfg.isEnabledIn(world.getName()), slimeStore != null, synthCfg.structures(), synthCfg.trees(),
            this::upgradeSyntheticForUnderground, deps.logger());
        this.pipeline = new ChunkPipeline(
            deps.plugin(), level, encoder, store, synthesizer,
            deps.encodeWorkers(), deps.synthWorkers(), deps.lightLoads(), () -> closed, watchers::hasHorizonWatcher);
    }

    private void submit(Runnable r) { if (!closed) deps.scheduler().submit(r); }

    public ChunkSynthesizer.Strategy synthesizerStrategy() { return synthesizer.strategy(); }
    public void watch(WatcherRegistry.Watcher watcher) { if (!closed) watchers.add(watcher); }
    public void unwatch(WatcherRegistry.Watcher watcher) { watchers.remove(watcher); }

    public void enqueueChanged(int x, int z, boolean immediate, boolean present) { submit(() -> changed(x, z, immediate, present)); }
    public void enqueueInvalidate(int x, int z) { submit(() -> invalidate(x, z, true)); }
    public void enqueueInvalidateFromNetwork(int x, int z) { submit(() -> handleNetworkDirty(x, z, true)); }
    public void enqueueDirtyFromNetwork(int x, int z) { submit(() -> handleNetworkDirty(x, z, false)); }

    public void enqueueBlockDelta(int cx, int cz, int sectionY, short localPos, BlockState state) {
        if (state != null) submit(() -> blockChangedFromNetwork(cx, cz, sectionY, localPos, state));
    }

    public void enqueueSectionDelta(int cx, int cz, int sectionY, short[] positions, BlockState[] states) {
        if (positions != null && states != null) submit(() -> sectionChangedFromNetwork(cx, cz, sectionY, positions, states));
    }

    public void enqueueUndergroundScan(int bx, int by, int bz, int vanillaRadius, int horizonRadius) {
        if (synthesizer.isActive()) submit(() -> { if (!closed) synthesizer.scanUndergroundAroundPlayer(bx, by, bz, vanillaRadius, horizonRadius); });
    }

    private synchronized void upgradeSyntheticForUnderground(long pos) {
        if (closed) return;
        long now = System.nanoTime();
        CompletableFuture<ChunkFrame> cached = deps.cache().peekDirect(cacheTable, pos, now);
        ChunkFrame frame = (cached != null && cached.isDone()) ? cached.getNow(null) : null;
        if (frame != null && frame.isSynthetic()) {
            deps.cache().removeDirect(cacheTable, pos);
            watchers.scheduleAll(pos, now);
            return;
        }
        if (jobs.get(pos) instanceof ChunkPipeline.ChunkFuture cf && cf.synthetic) {
            inFlightDirtyDeadline.put(pos, now);
            watchers.scheduleAll(pos, now);
        }
    }

    public synchronized void changed(int x, int z, boolean immediate, boolean present) {
        if (closed) return;
        long pos = ChunkKeys.pack(x, z);
        retry.remove(pos);
        knownEmptyLoaded.remove(pos);
        long now = System.nanoTime();
        store.observe(x, z, present, now);
        if (immediate) {
            watchers.calibrateAll(pos, present);
            clearChunkState(pos);
        } else if (!watchers.hasHorizonWatcher(pos)) {
            dirtyThrottle.clear(pos);
            deltaAggregator.discard(pos);
            if (jobs.containsKey(pos)) inFlightDirtyDeadline.put(pos, now);
            invalidationSeq++;
            deps.cache().removeDirect(cacheTable, pos);
        } else {
            scheduleRefresh(pos, dirtyThrottle.onDirty(pos, now));
        }
    }

    private void scheduleRefresh(long pos, long deadline) {
        if (jobs.containsKey(pos)) inFlightDirtyDeadline.put(pos, deadline);
        deps.cache().expireAtDirect(cacheTable, pos, deadline);
        watchers.scheduleAll(pos, deadline);
    }

    private void tripCircuitBreaker(long pos, long now) { scheduleRefresh(pos, dirtyThrottle.trip(pos, now)); }

    synchronized void blockChangedFromNetwork(int cx, int cz, int sectionY, short localPos, BlockState state) {
        if (closed) return;
        long pos = ChunkKeys.pack(cx, cz);
        knownEmptyLoaded.remove(pos);
        long now = System.nanoTime();
        if (deltaEnabled && watchers.hasHorizonWatcher(pos) && !dirtyThrottle.isHot(pos, now)
            && deltaAggregator.record(pos, sectionY, localPos, state) == DeltaAggregator.Result.TRIPPED) {
            store.observe(cx, cz, true, now);
            tripCircuitBreaker(pos, now);
            return;
        }
        handleNetworkDirty(cx, cz, false);
    }

    synchronized void sectionChangedFromNetwork(int cx, int cz, int sectionY, short[] positions, BlockState[] states) {
        if (closed) return;
        long pos = ChunkKeys.pack(cx, cz);
        knownEmptyLoaded.remove(pos);
        long now = System.nanoTime();
        if (deltaEnabled && positions != null && states != null && watchers.hasHorizonWatcher(pos) && !dirtyThrottle.isHot(pos, now)
            && deltaAggregator.recordSection(pos, sectionY, positions, states) == DeltaAggregator.Result.TRIPPED) {
            store.observe(cx, cz, true, now);
            tripCircuitBreaker(pos, now);
            return;
        }
        handleNetworkDirty(cx, cz, false);
    }

    private record Dispatch(DeltaAggregator.Batch batch, List<WatcherRegistry.Watcher> targets) {}

    public void flushDeltas() {
        if (closed || !deltaEnabled) return;
        List<Dispatch> dispatches;
        synchronized (this) {
            if (closed) return;
            if (deltaAggregator.pendingChunks() == 0) { deltaAggregator.advanceWindow(); return; }
            long now = System.nanoTime();
            LongArrayList tripped = new LongArrayList(4);
            List<DeltaAggregator.Batch> batches = deltaAggregator.drain(tripped);
            for (int i = 0, n = tripped.size(); i < n; i++) {
                long pos = tripped.getLong(i);
                if (watchers.hasHorizonWatcher(pos)) tripCircuitBreaker(pos, now);
            }
            if (batches.isEmpty()) return;
            WatcherRegistry.Watcher[] views = watchers.snapshot();
            dispatches = new ArrayList<>(batches.size());
            for (var batch : batches) {
                long pos = batch.chunkPos();
                if (!watchers.hasHorizonWatcher(pos)) continue;
                if (dirtyThrottle.isHot(pos, now)) { tripCircuitBreaker(pos, now); continue; }
                List<WatcherRegistry.Watcher> targets = new ArrayList<>(views.length);
                for (var view : views) if (view.hasDeliveredRealHorizon(pos)) targets.add(view);
                if (!targets.isEmpty()) dispatches.add(new Dispatch(batch, targets));
            }
        }
        int minSectionY = level.getMinSectionY(), maxSectionY = minSectionY + level.getSectionsCount();
        for (var dispatch : dispatches) {
            if (closed) return;
            var batch = dispatch.batch();
            long pos = batch.chunkPos();
            int cx = ChunkKeys.x(pos), cz = ChunkKeys.z(pos);
            List<Packet<?>> packets = new ArrayList<>(batch.sections().size());
            for (var it = batch.sections().int2ObjectEntrySet().fastIterator(); it.hasNext();) {
                var e = it.next();
                int sy = e.getIntKey();
                var map = e.getValue();
                if (sy < minSectionY || sy >= maxSectionY || map.isEmpty()) continue;
                var sp = SectionPos.of(cx, sy, cz);
                if (map.size() == 1) {
                    var single = map.short2ObjectEntrySet().iterator().next();
                    packets.add(new ClientboundBlockUpdatePacket(sp.relativeToBlockPos(single.getShortKey()), single.getValue()));
                } else {
                    packets.add(new ClientboundSectionBlocksUpdatePacket(sp, map));
                }
            }
            if (packets.isEmpty()) continue;
            for (var view : dispatch.targets()) view.sendDeltas(pos, packets);
        }
    }

    private boolean acceptNetworkEvent(Long2LongOpenHashMap map, long pos, long windowNs) {
        long now = System.nanoTime();
        long prev = map.get(pos);
        if (prev != Long.MIN_VALUE && now - prev < windowNs) {
            deps.dedupedInvalidates().increment();
            return false;
        }
        if (map.size() > 4096) map.long2LongEntrySet().removeIf(e -> now - e.getLongValue() > windowNs * 20);
        map.put(pos, now);
        return true;
    }

    synchronized boolean handleNetworkDirty(int x, int z, boolean fullInvalidate) {
        long pos = ChunkKeys.pack(x, z);
        if (closed || !acceptNetworkEvent(
            fullInvalidate ? recentInvalidate : recentDirty, pos,
            fullInvalidate ? INVALIDATE_WINDOW_NS : DIRTY_THROTTLE_NS)) return false;
        if (fullInvalidate) invalidate(x, z, true);
        else changed(x, z, false, true);
        return true;
    }

    public synchronized void invalidate(int x, int z, boolean observePresent) {
        if (closed) return;
        long pos = ChunkKeys.pack(x, z), now = System.nanoTime();
        clearChunkState(pos);
        if (observePresent) store.observe(x, z, true, now);
        watchers.scheduleAll(pos, now);
    }

    private void clearChunkState(long pos) {
        retry.remove(pos);
        knownEmptyLoaded.remove(pos);
        dirtyThrottle.clear(pos);
        deltaAggregator.clear(pos);
        inFlightDirtyDeadline.remove(pos);
        var job = jobs.remove(pos);
        if (job != null) job.complete(null);
        invalidationSeq++;
        deps.cache().removeDirect(cacheTable, pos);
    }

    private void resetAllState() {
        var pending = jobs.values().toArray(CompletableFuture<?>[]::new);
        jobs.clear();
        inFlightDirtyDeadline.clear();
        dirtyThrottle.clearAll();
        deltaAggregator.clearAll();
        for (var job : pending) job.complete(null);
        retry.clear();
        recentInvalidate.clear();
        recentDirty.clear();
        knownEmptyLoaded.clear();
        invalidationSeq++;
        deps.cache().clearDirect(cacheTable);
    }

    public synchronized void invalidateAll() {
        if (!closed) resetAllState();
    }

    public CompletableFuture<ChunkFrame> request(long pos, long now) {
        if (closed) return null;
        var fastCached = deps.cache().getDirect(cacheTable, pos, now);
        if (fastCached != null) return fastCached;
        synchronized (this) {
            if (closed) return null;
            var job = jobs.get(pos);
            if (job != null) return job;
            long after = retry.get(pos);
            if (after != Long.MIN_VALUE) {
                if (now - after < 0) return SKIP;
                retry.remove(pos);
            }
            var cached = deps.cache().peekDirect(cacheTable, pos, now);
            if (cached != null) return cached;
            int x = ChunkKeys.x(pos), z = ChunkKeys.z(pos);
            LevelChunk liveChunk = NmsWorldAccess.getFullChunkIfLoaded(level, x, z);
            boolean loaded = liveChunk != null, useLiveCapture = false;
            ChunkStore.Presence presence = null;
            if (loaded) {
                if (knownEmptyLoaded.contains(pos)) return airFuture;
                if (captureWindowStart == 0L || now - captureWindowStart >= CAPTURE_WINDOW_NS) {
                    captureWindowStart = now;
                    capturesInWindow = 0;
                }
                int maxCaptures = deps.config().liveCaptures();
                if (maxCaptures > 0 && capturesInWindow < maxCaptures) {
                    capturesInWindow++;
                    useLiveCapture = true;
                } else if (canSpilloverToDisk(liveChunk, pos, x, z, now)) {
                    useLiveCapture = false;
                } else if (maxCaptures == 0 && capturesInWindow < FALLBACK_LIVE_CAPTURES) {
                    capturesInWindow++;
                    useLiveCapture = true;
                } else {
                    return null;
                }
            } else {
                presence = store.presence(x, z, now);
                if (presence == ChunkStore.Presence.ABSENT) {
                    CompletableFuture<ChunkFrame> fast = synthesizer.trySynthesizeFastFuture(x, z, airFuture);
                    if (fast != null) {
                        if (fast != airFuture) deps.synthGenerated().increment();
                        return fast;
                    }
                }
                if (presence == ChunkStore.Presence.UNKNOWN && store.isProbing(x, z)) return null;
            }
            if (!deps.chunkSlots().tryAcquire()) {
                if (useLiveCapture) capturesInWindow--;
                return null;
            }
            dirtyThrottle.onRebuildStart(pos, now);
            var future = new ChunkPipeline.ChunkFuture();
            jobs.put(pos, future);
            future.orTimeout(10, TimeUnit.SECONDS).whenComplete((frame, error) ->
                onJobComplete(pos, x, z, future, frame, error, loaded));
            try {
                if (useLiveCapture) pipeline.captureLiveOnRegion(x, z, future);
                else if (!loaded && synthesizer.isActive() && presence == ChunkStore.Presence.ABSENT)
                    pipeline.synthesizeAsync(x, z, future);
                else pipeline.readFromStore(x, z, future);
            } catch (RuntimeException | LinkageError e) {
                future.completeExceptionally(e);
            }
            return future;
        }
    }

    private void onJobComplete(
        long pos, int x, int z, ChunkPipeline.ChunkFuture future,
        ChunkFrame frame, Throwable error, boolean trackEmptyLoaded
    ) {
        ChunkPipeline.releaseLightPermit(future);
        deps.chunkSlots().release();
        long completionNow, pendingDeadline, seqSnapshot;
        boolean dirtyDuringFlight, watched, doObserve = false, doCachePut = false;
        synchronized (this) {
            if (jobs.get(pos) != future || closed) return;
            jobs.remove(pos);
            completionNow = System.nanoTime();
            pendingDeadline = inFlightDirtyDeadline.remove(pos);
            dirtyDuringFlight = pendingDeadline != Long.MIN_VALUE;
            watched = dirtyDuringFlight && watchers.hasHorizonWatcher(pos);
            seqSnapshot = invalidationSeq;
            if (frame == null && !dirtyDuringFlight) {
                retry.put(pos, completionNow + (future.lightPending ? LIGHT_PENDING_RETRY : RETRY));
                if (retry.size() > 8192) retry.removeFirstLong();
            }
            if (error != null) {
                if (!warned || completionNow - lastWarning > 10_000_000_000L) {
                    warned = true;
                    lastWarning = completionNow;
                    deps.logger().log(Level.WARNING, "Skipping chunk " + x + "," + z, error);
                }
            } else if (frame != null) {
                if (!dirtyDuringFlight) {
                    doObserve = !future.synthetic;
                    if (frame == encoder.emptyFrame && trackEmptyLoaded) {
                        if (knownEmptyLoaded.size() > 16384) knownEmptyLoaded.clear();
                        knownEmptyLoaded.add(pos);
                    }
                }
                doCachePut = frame != encoder.emptyFrame && !frame.isTemplate() && (!dirtyDuringFlight || watched);
            }
        }
        if (watched) watchers.scheduleAll(pos, pendingDeadline);
        if (doObserve) store.observe(x, z, frame != encoder.emptyFrame, completionNow);
        if (future.synthetic && frame != null && frame != encoder.emptyFrame && !dirtyDuringFlight && !closed) {
            deps.synthGenerated().increment();
        }
        if (doCachePut && future.synthetic && store.presence(x, z, completionNow) == ChunkStore.Presence.PRESENT) {
            doCachePut = false;
        }
        if (doCachePut && !closed) {
            long cacheDeadline = pendingDeadline;
            if (!dirtyDuringFlight && future.unsavedLive) {
                long unsavedTtl = deps.config().refresh().hotRefreshNs();
                if (unsavedTtl > 0L) cacheDeadline = completionNow + unsavedTtl;
            }
            deps.cache().putDirect(cacheTable, pos, frame, completionNow, cacheDeadline);
            if (closed || invalidationSeq != seqSnapshot) deps.cache().removeDirect(cacheTable, pos);
        }
    }

    public synchronized long retryDeadline(long pos, long now) {
        long stored = retry.get(pos);
        return stored != Long.MIN_VALUE && stored - now > 0L ? stored : now + RETRY;
    }

    private boolean canSpilloverToDisk(LevelChunk chunk, long pos, int x, int z, long now) {
        return NmsWorldAccess.isChunkCleanOnDisk(chunk)
            && !dirtyThrottle.isHot(pos, now)
            && store.presence(x, z, now) == ChunkStore.Presence.PRESENT;
    }

    public synchronized void close() {
        closed = true;
        watchers.clear();
        resetAllState();
    }
}
