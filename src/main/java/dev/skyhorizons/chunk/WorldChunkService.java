package dev.skyhorizons.chunk;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.core.BoundedLong2LongLruMap;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.DirtyThrottle;
import dev.skyhorizons.core.LongCooldownMap;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.nms.NmsBridge;
import dev.skyhorizons.storage.AnvilChunkStore;
import dev.skyhorizons.storage.ChunkStore;
import dev.skyhorizons.storage.SlimeChunkStore;
import dev.skyhorizons.synth.ChunkSynthesizer;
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
import org.bukkit.plugin.Plugin;

import java.nio.file.Path;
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
    private static final int STRIPES = 16;
    private static final int STRIPE_MASK = STRIPES - 1;
    private static final CompletableFuture<ChunkFrame> SKIP = CompletableFuture.completedFuture(null);

    /**
     * Per-stripe chunk state isolating hot-path {@link #request} and {@link #onJobComplete}
     * from world-wide lock contention across concurrent Netty EventLoop and worker threads.
     */
    private static final class ChunkStripe {
        final Long2ObjectOpenHashMap<CompletableFuture<ChunkFrame>> jobs = new Long2ObjectOpenHashMap<>();
        final Long2LongOpenHashMap inFlightDirtyDeadline = new Long2LongOpenHashMap();
        final BoundedLong2LongLruMap retry = new BoundedLong2LongLruMap(512, Long.MIN_VALUE);
        final LongOpenHashSet knownEmptyLoaded = new LongOpenHashSet();
        final DirtyThrottle dirtyThrottle;
        volatile long invalidationSeq;

        ChunkStripe(DirtyThrottle.Config refreshCfg) {
            this.inFlightDirtyDeadline.defaultReturnValue(Long.MIN_VALUE);
            this.dirtyThrottle = new DirtyThrottle(refreshCfg, 1024);
        }
    }

    public final ServerLevel level;
    public final ChunkFrameEncoder encoder;
    public final int playerTrackingRange;
    public final boolean farPlayersEnabled;

    private final SharedDeps deps;
    private final FrameCache.SourceTable cacheTable;
    private final WatcherRegistry watchers = new WatcherRegistry();
    private final ChunkStore store;
    private final ChunkSynthesizer synthesizer;
    private final ChunkPipeline pipeline;
    private final ChunkStripe[] stripes = new ChunkStripe[STRIPES];
    private final Object deltaLock = new Object();
    private final Object captureLock = new Object();
    private final Object warnLock = new Object();
    private final DeltaAggregator deltaAggregator;
    private final boolean deltaEnabled;
    private final CompletableFuture<ChunkFrame> airFuture;

    private final LongCooldownMap recentInvalidate = new LongCooldownMap(64, 4096, INVALIDATE_WINDOW_NS * 20L);
    private final LongCooldownMap recentDirty = new LongCooldownMap(64, 4096, DIRTY_THROTTLE_NS * 20L);

    private long captureWindowStart, lastWarning;
    private int capturesInWindow;
    private boolean warned;
    public volatile boolean closed;

    public WorldChunkService(SharedDeps deps, ServerLevel level, String worldName, Path worldPath) {
        this.deps = deps;
        this.cacheTable = deps.cache().register(this);
        this.level = level;
        this.playerTrackingRange = NmsBridge.INSTANCE.playerTrackingRange(level);
        this.farPlayersEnabled = deps.config().farPlayers().isEnabledIn(worldName);
        this.encoder = new ChunkFrameEncoder(level, deps.config());
        DirtyThrottle.Config refreshCfg = deps.config().refresh();
        for (int i = 0; i < STRIPES; i++) {
            stripes[i] = new ChunkStripe(refreshCfg);
        }
        this.deltaEnabled = deps.config().deltaIntervalTicks() > 0 && !encoder.hasAntiXray();
        this.deltaAggregator = new DeltaAggregator(deps.config().deltaMaxBlocks(), DeltaAggregator.DEFAULT_MAX_WINDOWS);
        this.airFuture = CompletableFuture.completedFuture(encoder.emptyFrame);

        ChunkStore slimeStore = SlimeChunkStore.tryOpen(worldName, level.getMinSectionY(), level.getSectionsCount(), deps.ioWorkers());
        this.store = slimeStore != null ? slimeStore
            : new AnvilChunkStore(level, worldPath.resolve("region"), deps.ioWorkers(),
                pos -> submit(() -> invalidate(ChunkKeys.x(pos), ChunkKeys.z(pos), false)));

        var synthCfg = deps.config().terrainSynthesis();
        this.synthesizer = new ChunkSynthesizer(
            level, encoder, synthCfg.isEnabledIn(worldName), slimeStore != null, synthCfg.structures(), synthCfg.trees(),
            this::upgradeSyntheticForUnderground, deps.logger());
        this.pipeline = new ChunkPipeline(
            deps.plugin(), level, encoder, store, synthesizer,
            deps.encodeWorkers(), deps.synthWorkers(), deps.lightLoads(), () -> closed, watchers::hasHorizonWatcher);
    }

    private ChunkStripe stripe(long pos) {
        return stripes[ChunkKeys.shardIndex(pos, STRIPE_MASK)];
    }

    private boolean tryAcquireLiveCapture(int maxCaptures, long now) {
        synchronized (captureLock) {
            if (captureWindowStart == 0L || now - captureWindowStart >= CAPTURE_WINDOW_NS) {
                captureWindowStart = now;
                capturesInWindow = 0;
            }
            if (capturesInWindow < maxCaptures) {
                capturesInWindow++;
                return true;
            }
            return false;
        }
    }

    private void releaseLiveCapture() {
        synchronized (captureLock) {
            if (capturesInWindow > 0) capturesInWindow--;
        }
    }

    private void submit(Runnable r) { if (!closed) deps.scheduler().submit(r); }

    public ChunkSynthesizer.Strategy synthesizerStrategy() { return synthesizer.strategy(); }
    public boolean isDeltaEnabled() { return deltaEnabled; }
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

    private void upgradeSyntheticForUnderground(long pos) {
        if (closed) return;
        long now = System.nanoTime();
        CompletableFuture<ChunkFrame> cached = deps.cache().peekDirect(cacheTable, pos, now);
        ChunkFrame frame = (cached != null && cached.isDone()) ? cached.getNow(null) : null;
        if (frame != null && frame.isSynthetic()) {
            deps.cache().removeDirect(cacheTable, pos);
            watchers.scheduleAll(pos, now);
            return;
        }
        ChunkStripe s = stripe(pos);
        boolean notify = false;
        synchronized (s) {
            if (!closed && s.jobs.get(pos) instanceof ChunkPipeline.ChunkFuture cf && cf.synthetic) {
                s.inFlightDirtyDeadline.put(pos, now);
                notify = true;
            }
        }
        if (notify) watchers.scheduleAll(pos, now);
    }

    public void changed(int x, int z, boolean immediate, boolean present) {
        if (closed) return;
        long pos = ChunkKeys.pack(x, z);
        long now = System.nanoTime();
        store.observe(x, z, present, now);
        if (immediate) {
            watchers.calibrateAll(pos, present);
            clearChunkState(pos);
            return;
        }
        if (!watchers.hasHorizonWatcher(pos)) {
            synchronized (deltaLock) { deltaAggregator.discard(pos); }
            ChunkStripe s = stripe(pos);
            synchronized (s) {
                if (closed) return;
                s.retry.remove(pos);
                s.knownEmptyLoaded.remove(pos);
                s.dirtyThrottle.clear(pos);
                if (s.jobs.containsKey(pos)) s.inFlightDirtyDeadline.put(pos, now);
                s.invalidationSeq++;
            }
            deps.cache().removeDirect(cacheTable, pos);
            return;
        }
        ChunkStripe s = stripe(pos);
        long deadline;
        synchronized (s) {
            if (closed) return;
            s.retry.remove(pos);
            s.knownEmptyLoaded.remove(pos);
            deadline = s.dirtyThrottle.onDirty(pos, now);
            if (s.jobs.containsKey(pos)) s.inFlightDirtyDeadline.put(pos, deadline);
        }
        deps.cache().expireAtDirect(cacheTable, pos, deadline);
        watchers.scheduleAll(pos, deadline);
    }

    private void tripCircuitBreaker(long pos, long now) {
        ChunkStripe s = stripe(pos);
        long deadline;
        synchronized (s) {
            if (closed) return;
            deadline = s.dirtyThrottle.trip(pos, now);
            if (s.jobs.containsKey(pos)) s.inFlightDirtyDeadline.put(pos, deadline);
        }
        deps.cache().expireAtDirect(cacheTable, pos, deadline);
        watchers.scheduleAll(pos, deadline);
    }

    private boolean isHotChunk(long pos, long now) {
        ChunkStripe s = stripe(pos);
        synchronized (s) {
            return s.dirtyThrottle.isHot(pos, now);
        }
    }

    void blockChangedFromNetwork(int cx, int cz, int sectionY, short localPos, BlockState state) {
        if (closed) return;
        long pos = ChunkKeys.pack(cx, cz);
        ChunkStripe s = stripe(pos);
        long now = System.nanoTime();
        boolean hot;
        synchronized (s) {
            if (closed) return;
            s.knownEmptyLoaded.remove(pos);
            hot = s.dirtyThrottle.isHot(pos, now);
        }
        if (deltaEnabled && watchers.hasHorizonWatcher(pos) && !hot) {
            DeltaAggregator.Result res;
            synchronized (deltaLock) {
                res = deltaAggregator.record(pos, sectionY, localPos, state);
            }
            if (res == DeltaAggregator.Result.TRIPPED) {
                store.observe(cx, cz, true, now);
                tripCircuitBreaker(pos, now);
                return;
            }
        }
        handleNetworkDirty(cx, cz, false);
    }

    void sectionChangedFromNetwork(int cx, int cz, int sectionY, short[] positions, BlockState[] states) {
        if (closed) return;
        long pos = ChunkKeys.pack(cx, cz);
        ChunkStripe s = stripe(pos);
        long now = System.nanoTime();
        boolean hot;
        synchronized (s) {
            if (closed) return;
            s.knownEmptyLoaded.remove(pos);
            hot = s.dirtyThrottle.isHot(pos, now);
        }
        if (deltaEnabled && positions != null && states != null && watchers.hasHorizonWatcher(pos) && !hot) {
            DeltaAggregator.Result res;
            synchronized (deltaLock) {
                res = deltaAggregator.recordSection(pos, sectionY, positions, states);
            }
            if (res == DeltaAggregator.Result.TRIPPED) {
                store.observe(cx, cz, true, now);
                tripCircuitBreaker(pos, now);
                return;
            }
        }
        handleNetworkDirty(cx, cz, false);
    }

    private record Dispatch(DeltaAggregator.Batch batch, List<WatcherRegistry.Watcher> targets) {}

    public void flushDeltas() {
        if (closed || !deltaEnabled) return;
        long now = System.nanoTime();
        LongArrayList tripped = new LongArrayList(4);
        List<DeltaAggregator.Batch> batches;
        synchronized (deltaLock) {
            if (closed) return;
            if (deltaAggregator.pendingChunks() == 0) { deltaAggregator.advanceWindow(); return; }
            batches = deltaAggregator.drain(tripped);
        }
        for (int i = 0, n = tripped.size(); i < n; i++) {
            long pos = tripped.getLong(i);
            if (watchers.hasHorizonWatcher(pos)) tripCircuitBreaker(pos, now);
        }
        if (batches.isEmpty()) return;
        WatcherRegistry.Watcher[] views = watchers.snapshot();
        List<Dispatch> dispatches = new ArrayList<>(batches.size());
        for (var batch : batches) {
            long pos = batch.chunkPos();
            if (!watchers.hasHorizonWatcher(pos)) continue;
            if (isHotChunk(pos, now)) { tripCircuitBreaker(pos, now); continue; }
            List<WatcherRegistry.Watcher> targets = new ArrayList<>(views.length);
            for (var view : views) if (view.hasDeliveredRealHorizon(pos)) targets.add(view);
            if (!targets.isEmpty()) dispatches.add(new Dispatch(batch, targets));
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

    private boolean acceptNetworkEvent(LongCooldownMap map, long pos, long windowNs) {
        synchronized (deltaLock) {
            if (!map.tryAcquire(pos, System.nanoTime(), windowNs)) {
                deps.dedupedInvalidates().increment();
                return false;
            }
            return true;
        }
    }

    boolean handleNetworkDirty(int x, int z, boolean fullInvalidate) {
        long pos = ChunkKeys.pack(x, z);
        if (closed || !acceptNetworkEvent(
            fullInvalidate ? recentInvalidate : recentDirty, pos,
            fullInvalidate ? INVALIDATE_WINDOW_NS : DIRTY_THROTTLE_NS)) return false;
        if (fullInvalidate) invalidate(x, z, true);
        else changed(x, z, false, true);
        return true;
    }

    public void invalidate(int x, int z, boolean observePresent) {
        if (closed) return;
        long pos = ChunkKeys.pack(x, z), now = System.nanoTime();
        clearChunkState(pos);
        if (observePresent) store.observe(x, z, true, now);
        watchers.scheduleAll(pos, now);
    }

    private void clearChunkState(long pos) {
        synchronized (deltaLock) {
            deltaAggregator.clear(pos);
        }
        ChunkStripe s = stripe(pos);
        CompletableFuture<ChunkFrame> job;
        synchronized (s) {
            s.retry.remove(pos);
            s.knownEmptyLoaded.remove(pos);
            s.dirtyThrottle.clear(pos);
            s.inFlightDirtyDeadline.remove(pos);
            job = s.jobs.remove(pos);
            s.invalidationSeq++;
        }
        if (job != null) job.complete(null);
        deps.cache().removeDirect(cacheTable, pos);
    }

    private void resetAllState() {
        synchronized (deltaLock) {
            deltaAggregator.clearAll();
            recentInvalidate.clear();
            recentDirty.clear();
        }
        for (ChunkStripe s : stripes) {
            CompletableFuture<?>[] pending;
            synchronized (s) {
                pending = s.jobs.values().toArray(CompletableFuture<?>[]::new);
                s.jobs.clear();
                s.inFlightDirtyDeadline.clear();
                s.dirtyThrottle.clearAll();
                s.retry.clear();
                s.knownEmptyLoaded.clear();
                s.invalidationSeq++;
            }
            for (var job : pending) job.complete(null);
        }
        deps.cache().clearDirect(cacheTable);
    }

    public void invalidateAll() {
        if (!closed) resetAllState();
    }

    public CompletableFuture<ChunkFrame> request(long pos, long now) {
        if (closed) return null;
        var fastCached = deps.cache().getDirect(cacheTable, pos, now);
        if (fastCached != null) return fastCached;

        int x = ChunkKeys.x(pos), z = ChunkKeys.z(pos);
        LevelChunk liveChunk = NmsBridge.INSTANCE.getFullChunkIfLoaded(level, x, z);
        boolean loaded = liveChunk != null;
        ChunkStore.Presence presence = null;
        if (!loaded) {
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

        ChunkStripe s = stripe(pos);
        ChunkPipeline.ChunkFuture future;
        boolean useLiveCapture = false;
        synchronized (s) {
            if (closed) return null;
            var job = s.jobs.get(pos);
            if (job != null) return job;
            long after = s.retry.peek(pos);
            if (after != Long.MIN_VALUE) {
                if (now - after < 0) return SKIP;
                s.retry.remove(pos);
            }
            var cached = deps.cache().peekDirect(cacheTable, pos, now);
            if (cached != null) return cached;
            if (loaded) {
                if (!s.knownEmptyLoaded.isEmpty() && s.knownEmptyLoaded.contains(pos)) return airFuture;
                int maxCaptures = deps.config().liveCaptures();
                if (maxCaptures > 0 && tryAcquireLiveCapture(maxCaptures, now)) {
                    useLiveCapture = true;
                } else if (NmsBridge.isChunkCleanOnDisk(liveChunk)
                    && !s.dirtyThrottle.isHot(pos, now)
                    && store.presence(x, z, now) == ChunkStore.Presence.PRESENT) {
                    useLiveCapture = false;
                } else if (maxCaptures == 0 && tryAcquireLiveCapture(FALLBACK_LIVE_CAPTURES, now)) {
                    useLiveCapture = true;
                } else {
                    return null;
                }
            }
            if (!deps.chunkSlots().tryAcquire()) {
                if (useLiveCapture) releaseLiveCapture();
                return null;
            }
            s.dirtyThrottle.onRebuildStart(pos, now);
            future = new ChunkPipeline.ChunkFuture();
            s.jobs.put(pos, future);
        }
        final boolean trackEmptyLoaded = loaded;
        future.orTimeout(10, TimeUnit.SECONDS).whenComplete((frame, error) ->
            onJobComplete(pos, x, z, future, frame, error, trackEmptyLoaded));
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

    private void onJobComplete(
        long pos, int x, int z, ChunkPipeline.ChunkFuture future,
        ChunkFrame frame, Throwable error, boolean trackEmptyLoaded
    ) {
        ChunkPipeline.releaseLightPermit(future);
        deps.chunkSlots().release();
        ChunkStripe s = stripe(pos);
        long completionNow, pendingDeadline, seqSnapshot;
        boolean dirtyDuringFlight, watched, doObserve = false, doCachePut = false, logWarn = false;
        synchronized (s) {
            if (s.jobs.get(pos) != future || closed) return;
            s.jobs.remove(pos);
            completionNow = System.nanoTime();
            pendingDeadline = s.inFlightDirtyDeadline.isEmpty() ? Long.MIN_VALUE : s.inFlightDirtyDeadline.remove(pos);
            dirtyDuringFlight = pendingDeadline != Long.MIN_VALUE;
            watched = dirtyDuringFlight && watchers.hasHorizonWatcher(pos);
            seqSnapshot = s.invalidationSeq;
            if (frame == null && !dirtyDuringFlight && !future.cancelled) {
                s.retry.put(pos, completionNow + (future.lightPending ? LIGHT_PENDING_RETRY : RETRY));
            }
            if (error != null) {
                logWarn = true;
            } else if (frame != null) {
                if (!dirtyDuringFlight) {
                    doObserve = !future.synthetic;
                    if (frame == encoder.emptyFrame && trackEmptyLoaded) {
                        if (s.knownEmptyLoaded.size() > 1024) s.knownEmptyLoaded.clear();
                        s.knownEmptyLoaded.add(pos);
                    }
                }
                doCachePut = frame != encoder.emptyFrame && !frame.isTemplate() && (!dirtyDuringFlight || watched);
            }
        }
        if (logWarn) {
            boolean shouldLog = false;
            synchronized (warnLock) {
                if (!warned || completionNow - lastWarning > 10_000_000_000L) {
                    warned = true;
                    lastWarning = completionNow;
                    shouldLog = true;
                }
            }
            if (shouldLog) deps.logger().log(Level.WARNING, "Skipping chunk " + x + "," + z, error);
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
            if (closed || s.invalidationSeq != seqSnapshot) deps.cache().removeDirect(cacheTable, pos);
        }
    }

    public long retryDeadline(long pos, long now) {
        ChunkStripe s = stripe(pos);
        synchronized (s) {
            long stored = s.retry.peek(pos);
            return stored != Long.MIN_VALUE && stored - now > 0L ? stored : now + RETRY;
        }
    }

    public void close() {
        closed = true;
        watchers.close();
        resetAllState();
    }
}
