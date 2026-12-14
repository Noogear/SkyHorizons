package dev.skyhorizons;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.logging.Level;

final class ChunkSource {
    static final long RETRY = 30_000_000_000L;
    private final HashSet<ChunkView> watchers = new HashSet<>();
    final ServerLevel level;
    final SkyChunkEncoder encoder;
    private final SkyHorizons plugin;
    private final RegionPresenceIndex index;
    private final SlimeStorage slime;
    private final HashMap<Long, CompletableFuture<ChunkFrame>> jobs = new HashMap<>();
    private final HashMap<Long, Long> dirtySince = new HashMap<>();
    private final LinkedHashMap<Long, Long> retry = new LinkedHashMap<>();
    private static final CompletableFuture<ChunkFrame> SKIP = CompletableFuture.completedFuture(null);
    private final CompletableFuture<ChunkFrame> air;
    private long lastWarning;
    private boolean warned;
    volatile boolean closed;

    ChunkSource(SkyHorizons plugin, CraftWorld world) throws ReflectiveOperationException {
        this.plugin = plugin;
        level = world.getHandle();
        encoder = new SkyChunkEncoder(level, plugin.settings);
        air = CompletableFuture.completedFuture(encoder.empty);
        slime = SlimeStorage.find(world.getName());
        index = new RegionPresenceIndex(slime == null ? world.getWorldPath().resolve("region") : null, plugin.io);
    }

    synchronized void watch(ChunkView view) { if (!closed) watchers.add(view); }
    synchronized void unwatch(ChunkView view) { watchers.remove(view); }

    private void schedule(long pos, long firstEdit) {
        long deadline = firstEdit + plugin.settings.cooldown();
        for (var view : watchers) view.schedule(pos, deadline);
    }

    synchronized void changed(int x, int z, boolean immediate, boolean present) {
        if (closed) return;
        long pos = HorizonPacer.key(x, z);
        retry.remove(pos);
        long now = System.nanoTime();
        var key = new FrameCache.Key(this, pos);
        index.observe(x, z, present, now);
        if (immediate) {
            for (var view : watchers) view.calibrate(pos, present);
            dirtySince.remove(pos);
            var job = jobs.remove(pos);
            if (job != null) job.complete(null);
            plugin.cache.remove(key);
        } else {
            // Continuous edits must not cancel every snapshot before it can finish.
            if (jobs.containsKey(pos)) dirtySince.putIfAbsent(pos, now);
            plugin.cache.dirty(key, now);
            schedule(pos, now);
        }
    }

    synchronized CompletableFuture<ChunkFrame> request(long pos, long now) {
        if (closed) return null;
        var job = jobs.get(pos);
        if (job != null) return job;
        var after = retry.get(pos);
        if (after != null) {
            if (now - after < 0) return SKIP;
            retry.remove(pos);
        }
        int x = (int) pos, z = (int) (pos >> 32);
        var key = new FrameCache.Key(this, pos);
        var cached = plugin.cache.get(key, now);
        if (cached != null) return cached;
        boolean loaded = loaded(x, z);
        if (!loaded) {
            var state = index.get(x, z, now);
            if (state == RegionPresenceIndex.State.EMPTY) return air;
            if (state == RegionPresenceIndex.State.UNKNOWN && index.probing(x, z)) return null;
        }
        if (!plugin.slots.tryAcquire()) return null;
        var future = new CompletableFuture<ChunkFrame>();
        jobs.put(pos, future);
        future.orTimeout(10, TimeUnit.SECONDS).whenComplete((frame, error) -> {
            plugin.slots.release();
            synchronized (this) {
                if (!jobs.remove(pos, future) || closed) return;
                Long dirty = dirtySince.remove(pos);
                // The deadline may have passed while this older snapshot was still in flight.
                if (dirty != null) schedule(pos, dirty);
                if (frame == null && dirty == null) {
                    // Incomplete generation and transient I/O failures are neither air nor renderable.
                    retry.put(pos, System.nanoTime() + RETRY);
                    if (retry.size() > 8192) retry.pollFirstEntry();
                }
                if (error != null) {
                    if (!warned || System.nanoTime() - lastWarning > 10_000_000_000L) {
                        warned = true;
                        lastWarning = System.nanoTime();
                        plugin.getLogger().log(Level.WARNING, "Skipping chunk " + x + "," + z, error);
                    }
                } else if (frame != null) {
                    if (dirty == null) index.observe(x, z, frame != encoder.empty, System.nanoTime());
                    if (frame != encoder.empty) {
                        plugin.cache.put(key, frame, System.nanoTime());
                        if (dirty != null) plugin.cache.dirty(key, dirty);
                    }
                }
            }
        });
        try {
            if (loaded) {
                Bukkit.getRegionScheduler().execute(plugin, level.getWorld(), x, z, () -> {
                    if (future.isDone()) return;
                    try {
                        var chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
                        if (chunk == null) future.complete(null);
                        else if (SkyChunkEncoder.allAir(chunk)) future.complete(encoder.empty);
                        else {
                            var snapshot = encoder.capture(chunk, x, z);
                            encode(future, () -> encoder.pack(x, z, snapshot, false));
                        }
                    } catch (RuntimeException | LinkageError e) {
                        future.completeExceptionally(e);
                    }
                });
            } else if (slime != null) {
                encode(future, () -> {
                    var tag = slime.read(x, z, level.getMinSectionY(), level.getSectionsCount());
                    return tag == null ? encoder.empty : encoder.disk(x, z, tag);
                });
            } else {
                MoonriseRegionFileIO.loadDataAsync(level, x, z, MoonriseRegionFileIO.RegionFileType.CHUNK_DATA,
                    (tag, error) -> {
                        if (error != null) future.completeExceptionally(error);
                        else if (tag == null) future.complete(encoder.empty);
                        else encode(future, () -> encoder.disk(x, z, tag));
                    }, false, Priority.LOW);
            }
        } catch (RuntimeException | LinkageError e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    CompletableFuture<ChunkFrame> prepareLegacy(long pos) {
        if (closed || !plugin.slots.tryAcquire()) return null;
        var task = new CompletableFuture<ChunkFrame>();
        task.whenComplete((frame, error) -> plugin.slots.release());
        encode(task, () -> encoder.legacyEmpty((int) pos, (int) (pos >> 32)));
        return task;
    }

    private boolean loaded(int x, int z) {
        return level.getChunkSource().getChunkAtIfLoadedImmediately(x, z) != null;
    }

    private void encode(CompletableFuture<ChunkFrame> future, Supplier<ChunkFrame> work) {
        if (future.isDone()) return;
        try {
            future.completeAsync(work, plugin.workers);
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
    }

    synchronized void close() {
        closed = true;
        watchers.clear();
        var pending = jobs.values().toArray(CompletableFuture[]::new);
        jobs.clear();
        dirtySince.clear();
        for (var job : pending) job.cancel(false);
        plugin.cache.clear(this);
    }
}
