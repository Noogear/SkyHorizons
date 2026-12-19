package dev.skyhorizons.stream;

import dev.skyhorizons.chunk.WorldChunkService;
import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ChunkSpiral;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.core.TokenBucket;
import dev.skyhorizons.nms.NmsTransport;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.world.level.block.state.BlockState;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

/**
 * Per-connection EventLoop horizon chunk streamer.
 */
public final class HorizonStreamer {
    public record SharedDeps(
        Supplier<PluginConfig> config, TokenBucket globalBucket, boolean rawMode,
        LongAdder directSends, LongAdder fallbackSends, LongAdder realSends, LongAdder airSends, LongAdder wireBytes
    ) {}

    static final long MAX_TICK_NANOS = 4_000_000L;
    static final int GLOBAL_CLAIM_BATCH = 32 * 1024;
    static final long SYNTHETIC_LOW_HEADROOM_BYTES = 16 * 1024L;
    static final int MAX_COALESCE_BYTES = 64 * 1024;
    static final int UNDERGROUND_CURTAIN_RINGS = 2;
    private static final int MAX_INCREMENTAL_STEP = 4;
    private static final int MAX_ADAPTIVE_REAL_PER_TICK = 32;

    static final int MODE_FALLBACK = 0;
    static final int MODE_ZERO_COPY_PREFRAMED = 1;
    static final int MODE_COALESCED_PREFRAMED = 2;
    static final int MODE_DIRECT_UNFRAMED = 3;

    private final SharedDeps deps;
    private final TokenBucket personal;
    private int claimedGlobal;
    private boolean drainSawAir;
    boolean draining;
    private int resetGeneration;
    private float clientDesiredChunksPerTick = Float.NaN;

    final LinkPacer link = new LinkPacer();
    final ChunkView view = new ChunkView();
    final LongPredicate chunkLoaded = view::hasChunk;
    NmsTransport.DirectBinding direct;

    private volatile WorldChunkService source;
    private long[] order;
    private int originX, originZ, cursor, pullCounter;
    private final LongLinkedOpenHashSet pending = new LongLinkedOpenHashSet(256);
    private final LongArrayList unloadScratch = new LongArrayList(128);
    private volatile long sleepUntil;
    private volatile int lastX, lastZ, lastDistance, lastVanilla;
    private volatile boolean lastUnderground;
    private volatile int statSent, statQueue, statRefresh;

    public HorizonStreamer(SharedDeps deps) {
        this.deps = deps;
        this.personal = TokenBucket.local(deps.config().get().effectivePlayerRate(deps.rawMode()));
    }

    public void updateRate(long rate) { personal.updateRate(rate); }
    public void wake() { sleepUntil = 0; }

    void onClientBatchDesired(float desiredChunksPerTick) {
        if (Float.isFinite(desiredChunksPerTick) && desiredChunksPerTick > 0.0f) {
            this.clientDesiredChunksPerTick = Math.clamp(desiredChunksPerTick, 1.0f, 64.0f);
        }
    }

    int effectiveRealBudget(PluginConfig cfg) {
        int configured = cfg.real();
        float desired = clientDesiredChunksPerTick;
        if (Float.isNaN(desired)) return configured;
        int clientCap = Math.max(1, (int) Math.floor(desired));
        if (clientCap < configured) return clientCap;
        if (!link.inFallback() && clientCap > configured) {
            return Math.min(MAX_ADAPTIVE_REAL_PER_TICK, Math.min(clientCap, configured * 4));
        }
        return configured;
    }

    /** Event-driven drain invoked immediately on Pong ack or channel writability recovery. */
    void fastDrain(ChannelHandlerContext ctx) {
        if (draining || ctx == null || ctx.isRemoved() || !ctx.channel().isWritable()) return;
        WorldChunkService src = source;
        if (src == null || src.closed || view.queue.isEmpty()) return;
        long now = System.nanoTime();
        link.tick(now);
        if (!link.allows(now)) return;
        draining = true;
        try {
            PluginConfig cfg = deps.config().get();
            int gen = resetGeneration;
            boolean needsFlush = drainAvailable(ctx, src, cfg, effectiveRealBudget(cfg), now, now + (MAX_TICK_NANOS >>> 1));
            if (resetGeneration != gen) return;
            if (link.shouldProbe(now)) {
                ctx.write(new ClientboundPingPacket(link.startProbe(now)));
                needsFlush = true;
                if (resetGeneration != gen) return;
            }
            if (needsFlush) {
                ctx.flush();
                if (resetGeneration != gen) return;
            }
            int curSent = view.sent.size(), curQueue = view.queue.size() + pending.size();
            if (curSent != statSent) statSent = curSent;
            if (curQueue != statQueue) statQueue = curQueue;
        } finally {
            draining = false;
        }
    }

    private boolean drainAvailable(
        ChannelHandlerContext ctx, WorldChunkService src, PluginConfig cfg, int realBudget, long now, long deadline
    ) {
        var encoder = src.encoder;
        int threshold = encoder.emptyFrame.threshold();
        var target = direct == null ? null : direct.target(threshold);
        boolean preframed = target != null && direct.isPreframed();
        boolean encrypted = target == null || direct.isEncrypted();
        int mode = target == null ? MODE_FALLBACK
            : !preframed ? MODE_DIRECT_UNFRAMED
            : encrypted ? MODE_COALESCED_PREFRAMED
            : MODE_ZERO_COPY_PREFRAMED;
        boolean raw = threshold < 0;
        var registryAccess = mode == MODE_FALLBACK ? encoder.registryAccess() : null;

        int gen = resetGeneration;
        drainSawAir = false;
        int sentReal = drainReal(ctx, target, mode, encrypted, raw, registryAccess, realBudget, now, deadline);
        boolean flushed = sentReal > 0;
        if (resetGeneration != gen || source != src) return flushed;
        if (drainSawAir && sentReal >= 0 && link.allows(now)) {
            byte[] forgetPrefix = preframed ? encoder.forgetFramedPrefix : encoder.forgetPrefix;
            if (drainAir(ctx, target, mode, preframed, raw, registryAccess, forgetPrefix, cfg.air(), now, deadline) > 0) {
                flushed = true;
            }
        }
        return flushed;
    }

    static int effectiveRequestRadius(int distance, int vanilla, boolean deepUnderground) {
        return deepUnderground ? Math.min(distance, vanilla + UNDERGROUND_CURTAIN_RINGS) : distance;
    }

    boolean canSkipTick(WorldChunkService world, int x, int z, int distance, int vanilla, boolean deepUnderground) {
        long until = sleepUntil;
        if (until == 0 || view.woken) return false;
        if (world != source || x != lastX || z != lastZ || distance != lastDistance || vanilla != lastVanilla
            || deepUnderground != lastUnderground) return false;
        return until == Long.MAX_VALUE || System.nanoTime() - until < 0;
    }

    void notifyRefresh(long pos, boolean immediate) {
        var world = source;
        if (world == null || world.closed) return;
        int cx = ChunkKeys.x(pos), cz = ChunkKeys.z(pos);
        if (immediate) world.enqueueInvalidateFromNetwork(cx, cz);
        else world.enqueueDirtyFromNetwork(cx, cz);
    }

    void notifyBlockChange(int bx, int by, int bz, BlockState state) {
        var world = source;
        if (world == null || world.closed || state == null) return;
        world.enqueueBlockDelta(bx >> 4, bz >> 4, by >> 4, (short) (((bx & 15) << 8) | ((bz & 15) << 4) | (by & 15)), state);
    }

    void notifySectionChange(int cx, int cz, int sy, short[] positions, BlockState[] states) {
        var world = source;
        if (world != null && !world.closed && positions != null && states != null) world.enqueueSectionDelta(cx, cz, sy, positions, states);
    }

    void bindDeltaSink(ChannelHandlerContext ctx) {
        view.deltaSink = (chunkPos, packets) -> {
            if (ctx.isRemoved() || !ctx.channel().isActive()) return;
            ctx.executor().execute(() -> {
                if (ctx.isRemoved() || !ctx.channel().isWritable() || !view.hasDeliveredHorizon(chunkPos)) return;
                for (Object packet : packets) ctx.write(packet);
                ctx.flush();
            });
        };
    }

    void reset(ChannelHandlerContext ctx, boolean dimension) {
        resetGeneration++;
        var world = source;
        if (world != null) world.unwatch(view);
        LongArrayList toUnload = null;
        if (!dimension) {
            if (claimedGlobal > 0) { deps.globalBucket().refund(claimedGlobal); claimedGlobal = 0; }
            if (!view.sent.isEmpty()) {
                toUnload = new LongArrayList(view.sent.size());
                view.drainAllSent(toUnload);
            }
        }
        view.reset(dimension);
        link.reset();
        source = null;
        order = null;
        originX = originZ = cursor = pullCounter = statSent = statQueue = statRefresh = 0;
        lastUnderground = false;
        pending.clear();
        sleepUntil = 0;
        if (toUnload != null && !toUnload.isEmpty()) {
            unloadPositions(ctx, world, toUnload);
        }
    }

    int statSent() { return statSent; }
    int statQueue() { return statQueue; }
    int statRefresh() { return statRefresh; }
    String worldName() { var s = source; return s == null ? "none" : s.level.getWorld().getName(); }
    String pathMode() { return direct == null ? "fallback" : direct.modeLabel(); }

    private void unloadPositions(ChannelHandlerContext ctx, WorldChunkService world, LongArrayList positions) {
        if (positions.isEmpty()) return;
        var path = (direct != null && world != null && world.encoder.forgetPrefix != null)
            ? direct.target(world.encoder.emptyFrame.threshold()) : null;
        boolean preframed = path != null && direct.isPreframed();
        byte[] prefix = path != null ? (preframed ? world.encoder.forgetFramedPrefix : world.encoder.forgetPrefix) : null;
        NmsTransport.DirectBinding.unloadBatch(ctx, path, preframed, prefix, positions);
    }

    private void clearUnloadScratch() {
        unloadScratch.clear();
        if (unloadScratch.elements().length > 256) unloadScratch.trim(128);
    }

    void tick(ChannelHandlerContext ctx, WorldChunkService world, int x, int z,
              int distance, int vanilla, boolean deepUnderground, double moveDx, double moveDz, PacketObserver observer) {
        if (draining || ctx.isRemoved()) return;
        boolean resurfaced = lastUnderground && !deepUnderground;
        lastX = x; lastZ = z; lastDistance = distance; lastVanilla = vanilla; lastUnderground = deepUnderground;
        if (world == null || world.closed || distance <= vanilla) {
            if (source != null) { reset(ctx, false); ctx.flush(); }
            sleepUntil = Long.MAX_VALUE;
            return;
        }

        boolean flushAfterReturn = false;
        draining = true;
        try {
            int gen = resetGeneration;
            boolean needsFlush = false;
            if (source != world || x != view.x || z != view.z || distance != view.radius || vanilla != view.inner) {
                boolean worldChanged = source != world;
                int oldX = view.x, oldZ = view.z, oldRadius = view.radius, oldRetain = view.retainRadius, oldVanilla = view.inner;
                int maxStep = Math.max(Math.abs(x - oldX), Math.abs(z - oldZ));
                boolean incremental = source != null && !worldChanged && distance == oldRadius && vanilla == oldVanilla
                    && maxStep > 0 && maxStep <= MAX_INCREMENTAL_STEP;

                if (worldChanged && source != null) {
                    reset(ctx, true);
                    gen = resetGeneration;
                }
                view.move(x, z, distance, vanilla);
                if (source == null) world.watch(view);
                source = world;

                int retainRadius = distance + ChunkSpiral.UNLOAD_MARGIN;
                if (incremental) {
                    applyIncrementalMove(oldX, oldZ, x, z, distance, retainRadius, oldRetain, vanilla, maxStep);
                } else {
                    pending.clear();
                    view.pruneOutsideRetain(x, z, retainRadius, unloadScratch);
                    originX = x; originZ = z;
                    order = ChunkSpiral.offsets(distance, ChunkSpiral.direction(moveDx, moveDz));
                    cursor = ChunkSpiral.startCursor(order, vanilla);
                }
                if (!unloadScratch.isEmpty()) {
                    try {
                        unloadPositions(ctx, world, unloadScratch);
                    } finally {
                        clearUnloadScratch();
                    }
                    if (resetGeneration != gen) return;
                    needsFlush = true;
                    if (observer != null) {
                        observer.onChunksUnloaded(ctx, chunkLoaded);
                        if (resetGeneration != gen) return;
                    }
                }
            } else if (resurfaced && order != null) {
                // Player exited deep underground: sweep outward from vanilla border to fill any skipped outer rings.
                originX = x; originZ = z;
                cursor = ChunkSpiral.startCursor(order, vanilla);
            }

            if (!ctx.channel().isWritable()) {
                sleepUntil = 0;
                flushAfterReturn = true;
                return;
            }

            long now = System.nanoTime(), deadline = now + MAX_TICK_NANOS;
            link.tick(now);
            view.collect(now);
            var queue = view.queue;
            var refresh = view.refresh;
            int end = order != null ? order.length : 0;
            PluginConfig cfg = deps.config().get();
            int realBudget = effectiveRealBudget(cfg);
            int limit = Math.max(48, realBudget + cfg.air());

            for (int refreshOps = 0; !refresh.isEmpty() && queue.size() < limit; refreshOps++) {
                if ((refreshOps & 15) == 15 && System.nanoTime() - deadline >= 0) break;
                long pos = refresh.firstLong();
                var result = source.request(pos, now);
                if (result == null) break;
                queue.put(pos, result);
                refresh.removeFirstLong();
            }

            int reqRadius = effectiveRequestRadius(distance, vanilla, deepUnderground);
            int originShift = Math.max(Math.abs(originX - x), Math.abs(originZ - z));
            int maxOrderRing = deepUnderground ? (reqRadius + originShift) : Integer.MAX_VALUE;
            boolean orderAtOrigin = originShift == 0;
            boolean orderPaused = false;
            for (int i = 0; i < 256 && queue.size() < limit; i++) {
                if (i >= 32 && (i & 31) == 31 && System.nanoTime() - deadline >= 0) break;
                boolean hasPending = !pending.isEmpty(), hasOrder = !orderPaused && cursor < end;
                if (!hasPending && !hasOrder) break;
                if (hasPending && (!hasOrder || (pullCounter++ & 3) != 3)) {
                    long pos = pending.firstLong();
                    int dx = ChunkKeys.x(pos) - x, dz = ChunkKeys.z(pos) - z;
                    if (ChunkSpiral.within(dx, dz, reqRadius) && !ChunkSpiral.inNativeRange(dx, dz, vanilla) && view.missing(pos)) {
                        var result = source.request(pos, now);
                        if (result == null) break;
                        queue.put(pos, result);
                    }
                    pending.removeFirstLong();
                } else {
                    long offset = order[cursor];
                    int ox = ChunkKeys.x(offset), oz = ChunkKeys.z(offset);
                    if (deepUnderground && Math.max(Math.abs(ox), Math.abs(oz)) > maxOrderRing) {
                        orderPaused = true;
                        continue;
                    }
                    int px = originX + ox, pz = originZ + oz;
                    int dx = px - x, dz = pz - z;
                    if ((orderAtOrigin && !deepUnderground || ChunkSpiral.within(dx, dz, reqRadius))
                        && !ChunkSpiral.inNativeRange(dx, dz, vanilla)) {
                        long pos = ChunkKeys.pack(px, pz);
                        if (view.missing(pos)) {
                            var result = source.request(pos, now);
                            if (result == null) break;
                            queue.put(pos, result);
                        }
                    }
                    cursor++;
                }
            }

            if (!queue.isEmpty() && link.allows(now)) {
                if (drainAvailable(ctx, source, cfg, realBudget, now, deadline)) needsFlush = true;
                if (resetGeneration != gen) return;
            }
            if (link.shouldProbe(now)) {
                ctx.write(new ClientboundPingPacket(link.startProbe(now)));
                needsFlush = true;
                if (resetGeneration != gen) return;
            }
            if (needsFlush) {
                ctx.flush();
                if (resetGeneration != gen) return;
            }

            int curSent = view.sent.size(), curQueue = queue.size() + pending.size(), curRefresh = refresh.size();
            if (curSent != statSent) statSent = curSent;
            if (curQueue != statQueue) statQueue = curQueue;
            if (curRefresh != statRefresh) statRefresh = curRefresh;
            boolean orderDone = cursor >= end || orderPaused;
            boolean idle = queue.isEmpty() && refresh.isEmpty() && pending.isEmpty() && orderDone
                && link.outstanding() == 0 && !view.hasPendingEvents();
            sleepUntil = idle ? view.nextDueNanos() : 0;
        } finally {
            draining = false;
        }
        if (flushAfterReturn) ctx.flush();
    }

    private void applyIncrementalMove(int oldX, int oldZ, int x, int z,
                                      int distance, int retainRadius, int oldRetain, int vanilla, int maxStep) {
        int curX = oldX, curZ = oldZ;
        boolean singleStep = maxStep == 1, checkEnterInner = distance <= vanilla + 1;
        boolean checkNativeBounds = !singleStep || distance < vanilla + 2;
        while (curX != x || curZ != z) {
            int sx = Integer.compare(x, curX), sz = Integer.compare(z, curZ);
            int nextX = curX + sx, nextZ = curZ + sz;
            boolean hasSent = !view.sent.isEmpty(), hasPending = !pending.isEmpty();
            if (hasSent || hasPending) {
                for (long off : ChunkSpiral.enterOffsets(oldRetain, -sx, -sz)) {
                    int px = curX + ChunkKeys.x(off), pz = curZ + ChunkKeys.z(off);
                    if (!singleStep && ChunkSpiral.within(px - x, pz - z, retainRadius)) continue;
                    long pos = ChunkKeys.pack(px, pz);
                    if (hasPending) pending.remove(pos);
                    if (hasSent && view.removeSent(pos)) unloadScratch.add(pos);
                }
            }
            for (long off : ChunkSpiral.enterOffsets(distance, sx, sz)) {
                int px = nextX + ChunkKeys.x(off), pz = nextZ + ChunkKeys.z(off);
                if (!singleStep && !ChunkSpiral.within(px - x, pz - z, distance)) continue;
                if (checkEnterInner && ChunkSpiral.inNativeRange(px - x, pz - z, vanilla)) continue;
                long pos = ChunkKeys.pack(px, pz);
                if (view.missing(pos)) pending.add(pos);
            }
            for (long off : ChunkSpiral.nativeExitOffsets(vanilla, sx, sz)) {
                int px = curX + ChunkKeys.x(off), pz = curZ + ChunkKeys.z(off);
                if (checkNativeBounds) {
                    int dx = px - x, dz = pz - z;
                    if (!ChunkSpiral.within(dx, dz, distance) || ChunkSpiral.inNativeRange(dx, dz, vanilla)) continue;
                }
                long pos = ChunkKeys.pack(px, pz);
                if (view.missing(pos)) pending.add(pos);
            }
            curX = nextX; curZ = nextZ;
        }
    }

    /**
     * Hot 95%+ send path for non-air (real & synthetic) chunks: zero air/unload branches,
     * loop-invariant send mode resolved once, zero-branch {@code ChunkFrame.framedLength()} sizing.
     */
    int drainReal(ChannelHandlerContext ctx, ChannelHandlerContext target, int mode,
                  boolean encrypted, boolean raw, RegistryAccess registryAccess,
                  int remaining, long now, long deadline) {
        int sent = 0;
        int gen = resetGeneration, epoch = view.queueEpoch;
        var channel = ctx.channel();
        ByteBuf batchBuf = null;
        boolean ok = false;
        try {
            var it = view.queue.long2ObjectEntrySet().fastIterator();
            while (remaining > 0 && it.hasNext()) {
                if (!channel.isWritable()) break;
                var entry = it.next();
                var future = entry.getValue();
                if (!future.isDone()) continue;
                var frame = future.isCompletedExceptionally() ? null : future.getNow(null);
                long pos = entry.getLongKey();
                if (frame == null) {
                    var src = source;
                    view.schedule(pos, src != null ? src.retryDeadline(pos, now) : now + WorldChunkService.RETRY);
                    it.remove();
                    continue;
                }
                long fp = frame.fingerprint();
                if (fp == ChunkFrame.AIR) { drainSawAir = true; continue; }
                if (view.sent.get(pos) == fp) { it.remove(); continue; }
                if (sent > 0 && frame.isSynthetic() && channel.bytesBeforeUnwritable() < SYNTHETIC_LOW_HEADROOM_BYTES) continue;

                int bytes = switch (mode) {
                    case MODE_ZERO_COPY_PREFRAMED, MODE_COALESCED_PREFRAMED -> frame.framedLength();
                    case MODE_DIRECT_UNFRAMED -> frame.wireBodyLength();
                    default -> frame.bytes();
                };
                if (!spendBuckets(bytes, now)) { ok = true; return -1; }

                // Detach from view.queue BEFORE invoking Netty write() so any synchronous pipeline
                // callback (e.g. channel close -> reset -> queue.clear()) never corrupts the map/iterator.
                view.markSent(pos, fp, frame.exact());
                it.remove();
                switch (mode) {
                    case MODE_ZERO_COPY_PREFRAMED -> {
                        if (frame.directWire() != null) {
                            target.write(frame.wrapZeroCopyPreframed());
                        } else {
                            var buf = ctx.alloc().ioBuffer(bytes, bytes);
                            try {
                                frame.writePreframed(buf, ChunkKeys.x(pos), ChunkKeys.z(pos));
                            } catch (Throwable t) { buf.release(); throw t; }
                            target.write(buf);
                        }
                        deps.directSends().increment();
                    }
                    case MODE_COALESCED_PREFRAMED -> {
                        if (batchBuf != null && batchBuf.writableBytes() < bytes) {
                            ByteBuf flushMe = batchBuf;
                            batchBuf = null;
                            target.write(flushMe);
                            if (resetGeneration != gen) { ok = true; return sent; }
                        }
                        if (batchBuf == null) {
                            int cap = Math.max(bytes, Math.min(MAX_COALESCE_BYTES, bytes * Math.min(remaining, 8)));
                            batchBuf = ctx.alloc().ioBuffer(cap, Math.max(cap, bytes));
                        }
                        frame.writePreframed(batchBuf, ChunkKeys.x(pos), ChunkKeys.z(pos));
                        deps.directSends().increment();
                    }
                    case MODE_DIRECT_UNFRAMED -> {
                        if (!encrypted && frame.directWire() != null) {
                            target.write(frame.wrapZeroCopyUnframed());
                        } else {
                            var buf = ctx.alloc().ioBuffer(bytes, bytes);
                            try {
                                frame.writeUnframed(buf, ChunkKeys.x(pos), ChunkKeys.z(pos));
                            } catch (Throwable t) { buf.release(); throw t; }
                            target.write(buf);
                        }
                        deps.directSends().increment();
                    }
                    default -> {
                        ctx.write(frame.resolvePacket(registryAccess, ChunkKeys.x(pos), ChunkKeys.z(pos)));
                        deps.fallbackSends().increment();
                    }
                }
                link.sent(raw ? Math.max(256, bytes >>> 3) : bytes, now);
                deps.wireBytes().add(bytes);
                deps.realSends().increment();
                remaining--;
                sent++;
                if (view.queueEpoch != epoch) {
                    if (resetGeneration != gen) { ok = true; return sent; }
                    break;
                }
                if (remaining > 0 && (!channel.isWritable() || !link.allows(now))) break;
                if (sent >= 16 && (sent & 15) == 15 && System.nanoTime() - deadline >= 0) break;
            }
            ok = true;
            return sent;
        } finally {
            if (batchBuf != null) {
                if (ok && resetGeneration == gen && batchBuf.isReadable()) target.write(batchBuf);
                else batchBuf.release();
            }
        }
    }

    /** Dedicated cold path for air-only horizon chunks (invoked only when {@code drainSawAir} is true). */
    int drainAir(ChannelHandlerContext ctx, ChannelHandlerContext target, int mode,
                 boolean preframed, boolean raw, RegistryAccess registryAccess, byte[] forgetPrefix,
                 int remaining, long now, long deadline) {
        int sent = 0;
        int gen = resetGeneration, epoch = view.queueEpoch;
        var channel = ctx.channel();
        ByteBuf batchBuf = null;
        boolean ok = false;
        try {
            var it = view.queue.long2ObjectEntrySet().fastIterator();
            while (remaining > 0 && it.hasNext()) {
                if (!channel.isWritable()) break;
                var entry = it.next();
                var future = entry.getValue();
                if (!future.isDone()) continue;
                var frame = future.isCompletedExceptionally() ? null : future.getNow(null);
                if (frame == null || frame.fingerprint() != ChunkFrame.AIR) continue;
                long pos = entry.getLongKey();
                long prevFp = view.sent.get(pos);
                if (prevFp == ChunkFrame.AIR) { it.remove(); continue; }

                boolean canDirect = target != null && frame.template() != null;
                int bytes = !canDirect ? frame.bytes() : (preframed ? frame.framedLength() : frame.wireBodyLength());
                if (!spendBuckets(bytes, now)) { ok = true; return -1; }

                view.markSent(pos, ChunkFrame.AIR, frame.exact());
                it.remove();
                boolean needUnload = prevFp != Long.MIN_VALUE;
                if (canDirect) {
                    if (preframed) {
                        int unloadLen = (needUnload && forgetPrefix != null) ? forgetPrefix.length + 8 : 0;
                        int totalNeeded = unloadLen + bytes;
                        if (needUnload && forgetPrefix == null) {
                            if (batchBuf != null && batchBuf.isReadable()) {
                                ByteBuf flushMe = batchBuf; batchBuf = null; target.write(flushMe);
                                if (resetGeneration != gen) { ok = true; return sent; }
                            }
                            NmsTransport.DirectBinding.unloadSingle(ctx, null, null, pos);
                            if (resetGeneration != gen) { ok = true; return sent; }
                        }
                        if (batchBuf != null && batchBuf.writableBytes() < totalNeeded) {
                            ByteBuf flushMe = batchBuf; batchBuf = null; target.write(flushMe);
                            if (resetGeneration != gen) { ok = true; return sent; }
                        }
                        if (batchBuf == null) {
                            int cap = Math.max(totalNeeded, Math.min(MAX_COALESCE_BYTES, totalNeeded * Math.min(remaining, 16)));
                            batchBuf = ctx.alloc().ioBuffer(cap, Math.max(cap, totalNeeded));
                        }
                        if (unloadLen > 0) NmsTransport.DirectBinding.writeUnloadInto(batchBuf, forgetPrefix, pos);
                        frame.writePreframed(batchBuf, ChunkKeys.x(pos), ChunkKeys.z(pos));
                    } else {
                        if (needUnload) {
                            NmsTransport.DirectBinding.unloadSingle(ctx, target, forgetPrefix, pos);
                            if (resetGeneration != gen) { ok = true; return sent; }
                        }
                        var buf = ctx.alloc().ioBuffer(bytes, bytes);
                        try {
                            frame.writeUnframed(buf, ChunkKeys.x(pos), ChunkKeys.z(pos));
                        } catch (Throwable t) { buf.release(); throw t; }
                        target.write(buf);
                    }
                    deps.directSends().increment();
                } else {
                    if (batchBuf != null && batchBuf.isReadable()) {
                        ByteBuf flushMe = batchBuf; batchBuf = null; target.write(flushMe);
                        if (resetGeneration != gen) { ok = true; return sent; }
                    }
                    if (needUnload) {
                        NmsTransport.DirectBinding.unloadSingle(ctx, target, forgetPrefix, pos);
                        if (resetGeneration != gen) { ok = true; return sent; }
                    }
                    if (registryAccess == null && source != null) registryAccess = source.encoder.registryAccess();
                    ctx.write(frame.resolvePacket(registryAccess, ChunkKeys.x(pos), ChunkKeys.z(pos)));
                    deps.fallbackSends().increment();
                }
                link.sent(raw ? 256 : bytes, now);
                deps.wireBytes().add(bytes);
                deps.airSends().increment();
                remaining--;
                sent++;
                if (view.queueEpoch != epoch) {
                    if (resetGeneration != gen) { ok = true; return sent; }
                    break;
                }
                if (remaining > 0 && (!channel.isWritable() || !link.allows(now))) break;
                if (sent >= 16 && (sent & 15) == 15 && System.nanoTime() - deadline >= 0) break;
            }
            ok = true;
            return sent;
        } finally {
            if (batchBuf != null) {
                if (ok && resetGeneration == gen && batchBuf.isReadable()) target.write(batchBuf);
                else batchBuf.release();
            }
        }
    }

    private boolean spendBuckets(int bytes, long now) {
        if (!personal.spend(bytes, now)) return false;
        if (claimedGlobal < bytes) {
            int need = bytes - claimedGlobal, batch = Math.max(need, GLOBAL_CLAIM_BATCH);
            if (deps.globalBucket().spend(batch, now)) claimedGlobal += batch;
            else if (deps.globalBucket().spend(need, now)) claimedGlobal += need;
            else { personal.refund(bytes); return false; }
        }
        claimedGlobal -= bytes;
        return true;
    }
}
