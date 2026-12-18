package dev.skyhorizons.chunk;

import dev.skyhorizons.SkyHorizons;
import dev.skyhorizons.stream.ChunkView;
import dev.skyhorizons.stream.HorizonPacer;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class ChunkSource {
    public static final long RETRY = 30_000_000_000L;
    static final long LIGHT_PENDING_RETRY = 1_000_000_000L;
    static final long INVALIDATE_WINDOW_NS = 50_000_000L;
    static final long DIRTY_THROTTLE_NS = 250_000_000L;
    private static final long CAPTURE_WINDOW_NS = 50_000_000L;
    private static final int FALLBACK_LIVE_CAPTURES = 16;
    private static final ChunkView[] EMPTY_WATCHERS = new ChunkView[0];
    private static final VarHandle CHUNK_UNSAVED = resolveChunkUnsaved();

    private static VarHandle resolveChunkUnsaved() {
        try {
            return MethodHandles.privateLookupIn(ChunkAccess.class, MethodHandles.lookup())
                .findVarHandle(ChunkAccess.class, "unsaved", boolean.class);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }


    private final Object watcherLock = new Object();
    private final ObjectOpenHashSet<ChunkView> watchers = new ObjectOpenHashSet<>();
    private volatile ChunkView[] watcherSnapshot = EMPTY_WATCHERS;

    public final ServerLevel level;
    public final SkyChunkEncoder encoder;
    public final int playerTrackingRange;
    private final SkyHorizons plugin;
    private final FrameCache.SourceTable cacheTable;
    private volatile long invalidationSeq;
    private final RegionPresenceIndex index;
    private final SlimeStorage slime;
    private final UndergroundHintIndex undergroundHints = new UndergroundHintIndex();
    private final SurfaceSynthesizer synthesizer;
    private final DirtyPolicy dirtyPolicy;
    private final BlockDeltaBuffer deltaBuffer;
    private final boolean deltaEnabled;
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
    private static final CompletableFuture<ChunkFrame> SKIP = CompletableFuture.completedFuture(null);

    private static final class ChunkFuture extends CompletableFuture<ChunkFrame> {
        boolean lightPending;
        boolean unsavedLive;
        boolean synthetic;
        Semaphore lightPermit;
    }
    private final CompletableFuture<ChunkFrame> air;
    private long captureWindowStart;
    private int capturesInWindow;
    private long lastWarning;
    private boolean warned;
    public volatile boolean closed;

    public ChunkSource(SkyHorizons plugin, CraftWorld world) throws ReflectiveOperationException {
        this.plugin = plugin;
        this.cacheTable = plugin.cache.register(this);
        level = world.getHandle();
        int baseTrack = level.spigotConfig != null ? level.spigotConfig.playerTrackingRange : 48;
        playerTrackingRange = Math.max(0, level.getServer().getScaledTrackingDistance(baseTrack));
        encoder = new SkyChunkEncoder(level, plugin.settings);
        dirtyPolicy = new DirtyPolicy(plugin.settings.refresh());
        deltaEnabled = plugin.settings.deltaIntervalTicks() > 0 && !encoder.hasAntiXray();
        deltaBuffer = new BlockDeltaBuffer(plugin.settings.deltaMaxBlocks(), DirtyPolicy.DELTA_MAX_WINDOWS);
        air = CompletableFuture.completedFuture(encoder.empty);
        slime = SlimeStorage.find(world.getName());
        index = new RegionPresenceIndex(slime == null ? world.getWorldPath().resolve("region") : null, plugin.io,
            pos -> enqueueInvalidateFromDisk((int) pos, (int) (pos >> 32)));
        var unloadedCfg = plugin.settings.unloadedChunks();
        synthesizer = new SurfaceSynthesizer(level, encoder, unloadedCfg.mode().synthesizes(), unloadedCfg.structures(), unloadedCfg.trees(), undergroundHints, this::upgradeSyntheticForUnderground);
    }

    public SurfaceSynthesizer.Strategy synthesizerStrategy() {
        return synthesizer.strategy();
    }

    public void watch(ChunkView view) {
        if (closed) return;
        synchronized (watcherLock) {
            if (!closed && watchers.add(view)) {
                watcherSnapshot = watchers.toArray(EMPTY_WATCHERS);
            }
        }
    }

    public void unwatch(ChunkView view) {
        synchronized (watcherLock) {
            if (watchers.remove(view)) {
                watcherSnapshot = watchers.isEmpty() ? EMPTY_WATCHERS : watchers.toArray(EMPTY_WATCHERS);
            }
        }
    }

    private boolean hasHorizonWatcher(long pos) {
        for (var view : watcherSnapshot) {
            if (view.watchesHorizon(pos)) return true;
        }
        return false;
    }

    private void scheduleWatchers(long pos, long deadline) {
        for (var view : watcherSnapshot) view.schedule(pos, deadline);
    }

    private void tripCircuitBreaker(long pos, long now) {
        long deadline = dirtyPolicy.trip(pos, now);
        if (jobs.containsKey(pos)) inFlightDirtyDeadline.put(pos, deadline);
        plugin.cache.expireAtDirect(cacheTable, pos, deadline);
        scheduleWatchers(pos, deadline);
    }

    // Lock-free O(1) entry points from Main/Region/Netty threads into HorizonCoordinator.
    public void enqueueChanged(int x, int z, boolean immediate, boolean present) {
        if (closed) return;
        plugin.coordinator.submit(() -> changed(x, z, immediate, present));
    }

    public void enqueueInvalidate(int x, int z) {
        if (closed) return;
        plugin.coordinator.submit(() -> invalidate(x, z));
    }

    public void enqueueInvalidateFromNetwork(int x, int z) {
        if (closed) return;
        plugin.coordinator.submit(() -> invalidateFromNetwork(x, z));
    }

    public void enqueueDirtyFromNetwork(int x, int z) {
        if (closed) return;
        plugin.coordinator.submit(() -> dirtyFromNetwork(x, z));
    }

    public void enqueueBlockDelta(int cx, int cz, int sectionY, short localPos, BlockState state) {
        if (closed || state == null) return;
        plugin.coordinator.submit(() -> blockChangedFromNetwork(cx, cz, sectionY, localPos, state));
    }

    public void enqueueSectionDelta(int cx, int cz, int sectionY, short[] positions, BlockState[] states) {
        if (closed || positions == null || states == null) return;
        plugin.coordinator.submit(() -> sectionChangedFromNetwork(cx, cz, sectionY, positions, states));
    }

    private void enqueueInvalidateFromDisk(int x, int z) {
        if (closed) return;
        plugin.coordinator.submit(() -> invalidateFromDisk(x, z));
    }

    public void enqueueUndergroundScan(int bx, int by, int bz, int vanillaRadius, int horizonRadius) {
        if (closed || !synthesizer.isActive()) return;
        plugin.coordinator.submit(() -> {
            if (closed) return;
            undergroundHints.scanAroundPlayer(level, synthesizer.supportsUndergroundHints(), bx, by, bz, vanillaRadius, horizonRadius, this::upgradeSyntheticForUnderground);
        });
    }

    private synchronized void upgradeSyntheticForUnderground(long pos) {
        if (closed) return;
        long now = System.nanoTime();
        CompletableFuture<ChunkFrame> cached = plugin.cache.peekDirect(cacheTable, pos, now);
        ChunkFrame frame = (cached != null && cached.isDone()) ? cached.getNow(null) : null;
        if (frame != null && frame.fingerprint() == ChunkFrame.SYNTHETIC) {
            plugin.cache.removeDirect(cacheTable, pos);
            scheduleWatchers(pos, now);
            return;
        }
        var job = jobs.get(pos);
        if (job instanceof ChunkFuture cf && cf.synthetic) {
            inFlightDirtyDeadline.put(pos, now);
            scheduleWatchers(pos, now);
        }
    }

    public synchronized void changed(int x, int z, boolean immediate, boolean present) {
        if (closed) return;
        long pos = HorizonPacer.key(x, z);
        retry.remove(pos);
        knownEmptyLoaded.remove(pos);
        long now = System.nanoTime();
        index.observe(x, z, present, now);
        if (immediate) {
            for (var view : watcherSnapshot) view.calibrate(pos, present);
            dirtyPolicy.clear(pos);
            deltaBuffer.clear(pos);
            inFlightDirtyDeadline.remove(pos);
            var job = jobs.remove(pos);
            if (job != null) job.complete(null);
            invalidationSeq++;
            plugin.cache.removeDirect(cacheTable, pos);
        } else if (!hasHorizonWatcher(pos)) {
            dirtyPolicy.clear(pos);
            deltaBuffer.discard(pos);
            if (jobs.containsKey(pos)) inFlightDirtyDeadline.put(pos, now);
            invalidationSeq++;
            plugin.cache.removeDirect(cacheTable, pos);
        } else {
            long deadline = dirtyPolicy.onDirty(pos, now);
            if (jobs.containsKey(pos)) inFlightDirtyDeadline.put(pos, deadline);
            plugin.cache.expireAtDirect(cacheTable, pos, deadline);
            scheduleWatchers(pos, deadline);
        }
    }

    synchronized void blockChangedFromNetwork(int cx, int cz, int sectionY, short localPos, BlockState state) {
        if (closed) return;
        long pos = HorizonPacer.key(cx, cz);
        knownEmptyLoaded.remove(pos);
        long now = System.nanoTime();
        if (deltaEnabled && hasHorizonWatcher(pos) && !dirtyPolicy.isHot(pos, now)) {
            if (deltaBuffer.record(pos, sectionY, localPos, state) == BlockDeltaBuffer.Result.TRIPPED) {
                index.observe(cx, cz, true, now);
                tripCircuitBreaker(pos, now);
                return;
            }
        }
        dirtyFromNetwork(cx, cz);
    }

    synchronized void sectionChangedFromNetwork(int cx, int cz, int sectionY, short[] positions, BlockState[] states) {
        if (closed) return;
        long pos = HorizonPacer.key(cx, cz);
        knownEmptyLoaded.remove(pos);
        long now = System.nanoTime();
        if (deltaEnabled && positions != null && states != null && hasHorizonWatcher(pos) && !dirtyPolicy.isHot(pos, now)) {
            if (deltaBuffer.recordSection(pos, sectionY, positions, states) == BlockDeltaBuffer.Result.TRIPPED) {
                index.observe(cx, cz, true, now);
                tripCircuitBreaker(pos, now);
                return;
            }
        }
        dirtyFromNetwork(cx, cz);
    }

    private record Dispatch(BlockDeltaBuffer.Batch batch, List<ChunkView> targets) {}

    public void flushDeltas() {
        if (closed || !deltaEnabled) return;
        List<Dispatch> dispatches;
        synchronized (this) {
            if (closed) return;
            if (deltaBuffer.pendingChunks() == 0) {
                deltaBuffer.advanceWindow();
                return;
            }
            long now = System.nanoTime();
            LongArrayList tripped = new LongArrayList(4);
            List<BlockDeltaBuffer.Batch> batches = deltaBuffer.drain(tripped);
            for (int i = 0, n = tripped.size(); i < n; i++) {
                long pos = tripped.getLong(i);
                if (hasHorizonWatcher(pos)) tripCircuitBreaker(pos, now);
            }
            if (batches.isEmpty()) return;
            ChunkView[] views = watcherSnapshot;
            dispatches = new ArrayList<>(batches.size());
            for (var batch : batches) {
                long pos = batch.chunkPos();
                if (!hasHorizonWatcher(pos)) continue;
                if (dirtyPolicy.isHot(pos, now)) {
                    tripCircuitBreaker(pos, now);
                    continue;
                }
                List<ChunkView> targets = new ArrayList<>(views.length);
                for (var view : views) {
                    if (view.deltaSink != null && view.hasDeliveredRealHorizon(pos)) targets.add(view);
                }
                if (!targets.isEmpty()) dispatches.add(new Dispatch(batch, targets));
            }
        }
        int minSectionY = level.getMinSectionY();
        int maxSectionY = minSectionY + level.getSectionsCount();
        for (var dispatch : dispatches) {
            if (closed) return;
            var batch = dispatch.batch();
            var targets = dispatch.targets();
            long pos = batch.chunkPos();
            int cx = (int) pos, cz = (int) (pos >> 32);
            List<Packet<?>> packets = new ArrayList<>(batch.sections().size());
            for (var it = batch.sections().int2ObjectEntrySet().fastIterator(); it.hasNext();) {
                var e = it.next();
                int sy = e.getIntKey();
                if (sy < minSectionY || sy >= maxSectionY) continue;
                var map = e.getValue();
                if (map.isEmpty()) continue;
                var sectionPos = SectionPos.of(cx, sy, cz);
                if (map.size() == 1) {
                    var single = map.short2ObjectEntrySet().iterator().next();
                    BlockPos bp = sectionPos.relativeToBlockPos(single.getShortKey());
                    packets.add(new ClientboundBlockUpdatePacket(bp, single.getValue()));
                } else {
                    packets.add(new ClientboundSectionBlocksUpdatePacket(sectionPos, map));
                }
            }
            if (packets.isEmpty()) continue;
            for (var view : targets) {
                var sink = view.deltaSink;
                if (sink != null && view.hasDeliveredRealHorizon(pos)) sink.send(pos, packets);
            }
        }
    }

    synchronized boolean invalidateFromNetwork(int x, int z) {
        if (closed) return false;
        long pos = HorizonPacer.key(x, z);
        long now = System.nanoTime();
        long prev = recentInvalidate.get(pos);
        if (prev != Long.MIN_VALUE && now - prev < INVALIDATE_WINDOW_NS) {
            plugin.dedupedInvalidates.increment();
            return false;
        }
        if (recentInvalidate.size() > 4096) prune(recentInvalidate, now, INVALIDATE_WINDOW_NS * 20);
        recentInvalidate.put(pos, now);
        invalidate(x, z);
        return true;
    }

    synchronized boolean dirtyFromNetwork(int x, int z) {
        if (closed) return false;
        long pos = HorizonPacer.key(x, z);
        long now = System.nanoTime();
        long prev = recentDirty.get(pos);
        if (prev != Long.MIN_VALUE && now - prev < DIRTY_THROTTLE_NS) {
            plugin.dedupedInvalidates.increment();
            return false;
        }
        if (recentDirty.size() > 4096) prune(recentDirty, now, DIRTY_THROTTLE_NS * 20);
        recentDirty.put(pos, now);
        changed(x, z, false, true);
        return true;
    }

    private static void prune(Long2LongOpenHashMap map, long now, long maxAge) {
        map.long2LongEntrySet().removeIf(e -> now - e.getLongValue() > maxAge);
    }

    public synchronized void invalidate(int x, int z) {
        if (closed) return;
        long pos = HorizonPacer.key(x, z);
        retry.remove(pos);
        knownEmptyLoaded.remove(pos);
        dirtyPolicy.clear(pos);
        deltaBuffer.clear(pos);
        inFlightDirtyDeadline.remove(pos);
        var job = jobs.remove(pos);
        if (job != null) job.complete(null);
        long now = System.nanoTime();
        invalidationSeq++;
        plugin.cache.removeDirect(cacheTable, pos);
        index.observe(x, z, true, now);
        for (var view : watcherSnapshot) view.schedule(pos, now);
    }

    synchronized void invalidateFromDisk(int x, int z) {
        if (closed) return;
        long pos = HorizonPacer.key(x, z);
        retry.remove(pos);
        knownEmptyLoaded.remove(pos);
        dirtyPolicy.clear(pos);
        deltaBuffer.clear(pos);
        inFlightDirtyDeadline.remove(pos);
        var job = jobs.remove(pos);
        if (job != null) job.complete(null);
        long now = System.nanoTime();
        invalidationSeq++;
        plugin.cache.removeDirect(cacheTable, pos);
        for (var view : watcherSnapshot) view.schedule(pos, now);
    }

    public synchronized void invalidateAll() {
        if (closed) return;
        retry.clear();
        dirtyPolicy.clearAll();
        deltaBuffer.clearAll();
        inFlightDirtyDeadline.clear();
        recentInvalidate.clear();
        recentDirty.clear();
        knownEmptyLoaded.clear();
        var pending = jobs.values().toArray(CompletableFuture<?>[]::new);
        jobs.clear();
        for (var job : pending) job.complete(null);
        invalidationSeq++;
        plugin.cache.clearDirect(cacheTable);
    }

    public CompletableFuture<ChunkFrame> request(long pos, long now) {
        if (closed) return null;
        var fastCached = plugin.cache.getDirect(cacheTable, pos, now);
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
            var cached = plugin.cache.peekDirect(cacheTable, pos, now);
            if (cached != null) return cached;
            int x = (int) pos, z = (int) (pos >> 32);
            var liveChunk = level.moonrise$getFullChunkIfLoaded(x, z);
            boolean loaded = liveChunk != null;
            boolean useLiveCapture = false;
            if (loaded) {
                if (knownEmptyLoaded.contains(pos)) return air;
                if (captureWindowStart == 0L || now - captureWindowStart >= CAPTURE_WINDOW_NS) {
                    captureWindowStart = now;
                    capturesInWindow = 0;
                }
                int maxCaptures = plugin.settings.liveCaptures();
                if (maxCaptures == 0) {
                    if (canSpilloverToDisk(liveChunk, pos, x, z, now)) {
                        useLiveCapture = false;
                    } else if (capturesInWindow < FALLBACK_LIVE_CAPTURES) {
                        capturesInWindow++;
                        useLiveCapture = true;
                    } else {
                        return null;
                    }
                } else if (capturesInWindow < maxCaptures) {
                    capturesInWindow++;
                    useLiveCapture = true;
                } else if (canSpilloverToDisk(liveChunk, pos, x, z, now)) {
                    useLiveCapture = false;
                } else {
                    return null;
                }
            } else {
                var state = index.get(x, z, now);
                if (state == RegionPresenceIndex.State.EMPTY) {
                    if (!synthesizer.isActive()) return air;
                } else if (state == RegionPresenceIndex.State.UNKNOWN && index.probing(x, z)) {
                    return null;
                }
            }
            if (!plugin.slots.tryAcquire()) {
                if (useLiveCapture) capturesInWindow--;
                return null;
            }
            dirtyPolicy.onRebuildStart(pos, now);
            var future = new ChunkFuture();
            jobs.put(pos, future);
            final boolean trackEmptyLoaded = loaded;
            future.orTimeout(10, TimeUnit.SECONDS).whenComplete((frame, error) -> {
                releaseLightPermit(future);
                plugin.slots.release();
                long completionNow;
                long pendingDeadline;
                boolean dirtyDuringFlight;
                boolean watched;
                boolean doObserve = false;
                boolean doCachePut = false;
                long seqSnapshot;
                synchronized (this) {
                    if (jobs.get(pos) != future || closed) return;
                    jobs.remove(pos);
                    completionNow = System.nanoTime();
                    pendingDeadline = inFlightDirtyDeadline.remove(pos);
                    dirtyDuringFlight = pendingDeadline != Long.MIN_VALUE;
                    watched = dirtyDuringFlight && hasHorizonWatcher(pos);
                    seqSnapshot = invalidationSeq;
                    if (frame == null && !dirtyDuringFlight) {
                        long backoff = future.lightPending ? LIGHT_PENDING_RETRY : RETRY;
                        retry.put(pos, completionNow + backoff);
                        if (retry.size() > 8192) retry.removeFirstLong();
                    }
                    if (error != null) {
                        if (!warned || completionNow - lastWarning > 10_000_000_000L) {
                            warned = true;
                            lastWarning = completionNow;
                            plugin.getLogger().log(Level.WARNING, "Skipping chunk " + x + "," + z, error);
                        }
                    } else if (frame != null) {
                        if (!dirtyDuringFlight) {
                            // Synthetic frames do not exist on disk; never mark them PRESENT in RegionPresenceIndex.
                            doObserve = !future.synthetic;
                            if (frame == encoder.empty && trackEmptyLoaded) {
                                if (knownEmptyLoaded.size() > 16384) knownEmptyLoaded.clear();
                                knownEmptyLoaded.add(pos);
                            }
                        }
                        doCachePut = frame != encoder.empty && (!dirtyDuringFlight || watched);
                    }
                }
                if (watched) scheduleWatchers(pos, pendingDeadline);
                if (doObserve) index.observe(x, z, frame != encoder.empty, completionNow);
                if (future.synthetic && frame != null && frame != encoder.empty && !dirtyDuringFlight && !closed) {
                    plugin.synthGenerated.increment();
                }
                if (doCachePut && !closed) {
                    long cacheDeadline = pendingDeadline;
                    if (!dirtyDuringFlight && future.unsavedLive) {
                        long unsavedTtl = plugin.settings.refresh().hotRefreshNs();
                        if (unsavedTtl > 0L) cacheDeadline = completionNow + unsavedTtl;
                    }
                    plugin.cache.putDirect(cacheTable, pos, frame, completionNow, cacheDeadline);
                    if (closed || invalidationSeq != seqSnapshot) {
                        plugin.cache.removeDirect(cacheTable, pos);
                    }
                }
            });
            try {
                if (useLiveCapture) {
                    captureLiveOnRegion(x, z, future);
                } else if (!loaded && synthesizer.isActive() && index.get(x, z, now) == RegionPresenceIndex.State.EMPTY) {
                    synthesizeAsync(x, z, future);
                } else if (slime != null) {
                    encode(future, () -> {
                        var tag = slime.read(x, z, level.getMinSectionY(), level.getSectionsCount());
                        return tag == null ? encoder.empty : encoder.disk(x, z, tag);
                    });
                } else {
                    MoonriseRegionFileIO.loadDataAsync(level, x, z, MoonriseRegionFileIO.RegionFileType.CHUNK_DATA,
                        (tag, error) -> {
                            if (error != null) future.completeExceptionally(error);
                            else if (tag == null) {
                                if (synthesizer.isActive()) synthesizeAsync(x, z, future);
                                else future.complete(encoder.empty);
                            } else {
                                encodeDiskOrRelight(x, z, tag, future);
                            }
                        }, false, Priority.LOW);
                }
            } catch (RuntimeException | LinkageError e) {
                future.completeExceptionally(e);
            }
            return future;
        }
    }

    private boolean tryAttachLightPermit(ChunkFuture future) {
        Semaphore sem = plugin.lightLoads;
        if (!sem.tryAcquire()) return false;
        synchronized (future) {
            if (future.isDone() || closed) {
                sem.release();
                return false;
            }
            future.lightPermit = sem;
            return true;
        }
    }

    private static void releaseLightPermit(ChunkFuture future) {
        Semaphore sem;
        synchronized (future) {
            sem = future.lightPermit;
            future.lightPermit = null;
        }
        if (sem != null) sem.release();
    }

    private void captureLiveOnRegion(int x, int z, ChunkFuture future) {
        if (closed || future.isDone()) return;
        Bukkit.getRegionScheduler().execute(plugin, level.getWorld(), x, z, () -> {
            if (future.isDone()) return;
            try {
                var chunk = level.moonrise$getFullChunkIfLoaded(x, z);
                if (chunk == null) future.complete(null);
                else if (!chunk.isLightCorrect()) {
                    future.lightPending = true;
                    future.complete(null);
                } else if (SkyChunkEncoder.allAir(chunk)) {
                    future.complete(encoder.empty);
                } else {
                    future.unsavedLive = chunk.isUnsaved();
                    var snapshot = encoder.capture(chunk, x, z);
                    encode(future, () -> encoder.pack(x, z, snapshot, false));
                }
            } catch (RuntimeException | LinkageError e) {
                future.completeExceptionally(e);
            }
        });
    }

    private void encodeDiskOrRelight(int x, int z, net.minecraft.nbt.CompoundTag tag, ChunkFuture future) {
        if (closed || future.isDone()) return;
        try {
            plugin.workers.execute(() -> {
                if (closed || future.isDone()) return;
                try {
                    var res = encoder.diskResult(x, z, tag);
                    switch (res.status()) {
                        case OK -> future.complete(res.frame());
                        case NEEDS_LIGHT -> recoverLight(x, z, future);
                        case UNAVAILABLE -> future.complete(null);
                    }
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
    }

    // Only verified FULL chunks missing valid disk lighting reach this point; Priority.LOWER avoids competing with live chunks.
    private void recoverLight(int x, int z, ChunkFuture future) {
        if (closed || future.isDone() || !tryAttachLightPermit(future)) {
            future.lightPending = true;
            future.complete(null);
            return;
        }
        try {
            level.moonrise$getChunkTaskScheduler().scheduleChunkLoad(
                x, z, ChunkStatus.LIGHT, true, Priority.LOWER,
                chunk -> {
                    if (closed || future.isDone()) {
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
                        } else if (SkyChunkEncoder.allAir(chunk)) {
                            releaseLightPermit(future);
                            future.complete(encoder.empty);
                        } else {
                            var snap = encoder.capture(chunk, x, z);
                            releaseLightPermit(future);
                            encode(future, () -> encoder.pack(x, z, snap, false));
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

    public synchronized long retryDeadline(long pos, long now) {
        long stored = retry.get(pos);
        return stored != Long.MIN_VALUE && stored - now > 0L ? stored : now + RETRY;
    }

    public CompletableFuture<ChunkFrame> prepareLegacy(long pos) {
        if (closed || !plugin.slots.tryAcquire()) return null;
        var task = new CompletableFuture<ChunkFrame>();
        task.whenComplete((frame, error) -> plugin.slots.release());
        encode(task, () -> encoder.legacyEmpty((int) pos, (int) (pos >> 32)));
        return task;
    }

    private boolean canSpilloverToDisk(LevelChunk chunk, long pos, int x, int z, long now) {
        if (CHUNK_UNSAVED == null || !chunk.isLightCorrect()) return false;
        if ((boolean) CHUNK_UNSAVED.get(chunk) || dirtyPolicy.isHot(pos, now)) return false;
        return slime != null || index.get(x, z, now) == RegionPresenceIndex.State.PRESENT;
    }


    private void synthesizeAsync(int x, int z, ChunkFuture future) {
        if (closed || future.isDone()) return;
        future.synthetic = true;
        try {
            plugin.synthesizers.execute(() -> {
                if (closed || future.isDone()) return;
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

    private void encode(CompletableFuture<ChunkFrame> future, Supplier<ChunkFrame> work) {
        if (future.isDone()) return;
        try {
            future.completeAsync(work, plugin.workers);
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
    }

    public synchronized void close() {
        closed = true;
        synchronized (watcherLock) {
            watchers.clear();
            watcherSnapshot = EMPTY_WATCHERS;
        }
        var pending = jobs.values().toArray(CompletableFuture<?>[]::new);
        jobs.clear();
        inFlightDirtyDeadline.clear();
        dirtyPolicy.clearAll();
        deltaBuffer.clearAll();
        for (var job : pending) job.complete(null);
        retry.clear();
        recentInvalidate.clear();
        recentDirty.clear();
        knownEmptyLoaded.clear();
        invalidationSeq++;
        plugin.cache.clearDirect(cacheTable);
    }
}
