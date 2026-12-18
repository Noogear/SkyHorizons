package dev.skyhorizons.stream;

import dev.skyhorizons.chunk.WorldChunkService;
import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ChunkSpiral;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.core.TokenBucket;
import dev.skyhorizons.nms.NmsTransport;
import io.netty.channel.ChannelHandlerContext;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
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
    private static final int MAX_INCREMENTAL_STEP = 4;

    private final SharedDeps deps;
    private final TokenBucket personal;
    private int claimedGlobal;
    private boolean drainSawAir;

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
    private volatile int statSent, statQueue, statRefresh;

    public HorizonStreamer(SharedDeps deps) {
        this.deps = deps;
        this.personal = TokenBucket.local(deps.config().get().effectivePlayerRate(deps.rawMode()));
    }

    public void updateRate(long rate) { personal.updateRate(rate); }
    public void wake() { sleepUntil = 0; }

    boolean canSkipTick(WorldChunkService world, int x, int z, int distance, int vanilla) {
        long until = sleepUntil;
        if (until == 0 || view.woken) return false;
        if (world != source || x != lastX || z != lastZ || distance != lastDistance || vanilla != lastVanilla) return false;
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
        var world = source;
        if (world != null) world.unwatch(view);
        if (!dimension) {
            if (claimedGlobal > 0) { deps.globalBucket().refund(claimedGlobal); claimedGlobal = 0; }
            if (!view.sent.isEmpty()) {
                unloadScratch.clear();
                for (var it = view.sent.keySet().iterator(); it.hasNext();) unloadScratch.add(it.nextLong());
                unloadPositions(ctx, world, unloadScratch);
                clearUnloadScratch();
            }
        }
        view.reset(dimension);
        link.reset();
        source = null;
        order = null;
        originX = originZ = cursor = pullCounter = statSent = statQueue = statRefresh = 0;
        pending.clear();
        clearUnloadScratch();
        sleepUntil = 0;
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
              int playerBlockX, int playerBlockY, int playerBlockZ,
              int distance, int vanilla, double moveDx, double moveDz, PacketObserver observer) {
        lastX = x; lastZ = z; lastDistance = distance; lastVanilla = vanilla;
        if (world == null || world.closed || distance <= vanilla) {
            if (source != null) { reset(ctx, false); ctx.flush(); }
            sleepUntil = Long.MAX_VALUE;
            return;
        }

        boolean needsFlush = false;
        if (source != world || x != view.x || z != view.z || distance != view.radius || vanilla != view.inner) {
            boolean worldChanged = source != world;
            int oldX = view.x, oldZ = view.z, oldRadius = view.radius, oldRetain = view.retainRadius, oldVanilla = view.inner;
            int maxStep = Math.max(Math.abs(x - oldX), Math.abs(z - oldZ));
            boolean incremental = source != null && !worldChanged && distance == oldRadius && vanilla == oldVanilla
                && maxStep > 0 && maxStep <= MAX_INCREMENTAL_STEP;

            if (worldChanged && source != null) reset(ctx, true);
            view.move(x, z, distance, vanilla);
            if (source == null) world.watch(view);
            source = world;
            world.enqueueUndergroundScan(playerBlockX, playerBlockY, playerBlockZ, vanilla, distance);

            int retainRadius = distance + ChunkSpiral.UNLOAD_MARGIN;
            if (incremental) {
                applyIncrementalMove(oldX, oldZ, x, z, distance, retainRadius, oldRetain, vanilla, maxStep);
            } else {
                pending.clear();
                for (var it = view.sent.keySet().iterator(); it.hasNext();) {
                    long pos = it.nextLong();
                    if (!ChunkSpiral.within(ChunkKeys.x(pos) - x, ChunkKeys.z(pos) - z, retainRadius)) {
                        unloadScratch.add(pos);
                        it.remove();
                    }
                }
                originX = x; originZ = z;
                order = ChunkSpiral.offsets(distance, ChunkSpiral.direction(moveDx, moveDz));
                cursor = ChunkSpiral.startCursor(order, vanilla);
            }
            if (!unloadScratch.isEmpty()) {
                unloadPositions(ctx, world, unloadScratch);
                view.removeExactSentBatch(unloadScratch);
                clearUnloadScratch();
                needsFlush = true;
                if (observer != null) observer.onChunksUnloaded(ctx, chunkLoaded);
            }
        }

        if (!ctx.channel().isWritable()) { ctx.flush(); sleepUntil = 0; return; }

        long now = System.nanoTime(), deadline = now + MAX_TICK_NANOS;
        link.tick(now);
        view.collect(now);
        var queue = view.queue;
        var refresh = view.refresh;
        int end = order != null ? order.length : 0;
        PluginConfig cfg = deps.config().get();
        int limit = Math.max(48, cfg.real() + cfg.air());

        for (int refreshOps = 0; !refresh.isEmpty() && queue.size() < limit; refreshOps++) {
            if ((refreshOps & 15) == 15 && System.nanoTime() - deadline >= 0) break;
            long pos = refresh.firstLong();
            var result = source.request(pos, now);
            if (result == null) break;
            queue.put(pos, result);
            refresh.removeFirstLong();
        }

        boolean orderAtOrigin = originX == x && originZ == z;
        for (int i = 0; i < 256 && queue.size() < limit; i++) {
            if (i >= 32 && (i & 31) == 31 && System.nanoTime() - deadline >= 0) break;
            boolean hasPending = !pending.isEmpty(), hasOrder = cursor < end;
            if (!hasPending && !hasOrder) break;
            if (hasPending && (!hasOrder || (pullCounter++ & 3) != 3)) {
                long pos = pending.firstLong();
                int dx = ChunkKeys.x(pos) - x, dz = ChunkKeys.z(pos) - z;
                if (ChunkSpiral.within(dx, dz, distance) && !ChunkSpiral.inNativeRange(dx, dz, vanilla) && view.missing(pos)) {
                    var result = source.request(pos, now);
                    if (result == null) break;
                    queue.put(pos, result);
                }
                pending.removeFirstLong();
            } else {
                long offset = order[cursor];
                int px = originX + ChunkKeys.x(offset), pz = originZ + ChunkKeys.z(offset);
                int dx = px - x, dz = pz - z;
                if ((orderAtOrigin || ChunkSpiral.within(dx, dz, distance)) && !ChunkSpiral.inNativeRange(dx, dz, vanilla)) {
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
            var path = direct == null ? null : direct.target(source.encoder.emptyFrame.threshold());
            boolean preframed = path != null && direct.isPreframed();
            drainSawAir = false;
            int sentReal = drain(ctx, path, preframed, false, cfg.real(), now, deadline);
            if (sentReal > 0) needsFlush = true;
            if (drainSawAir && sentReal >= 0 && link.allows(now)) {
                if (drain(ctx, path, preframed, true, cfg.air(), now, deadline) > 0)
                    needsFlush = true;
            }
        }
        if (link.shouldProbe(now)) { ctx.write(new ClientboundPingPacket(link.startProbe(now))); needsFlush = true; }
        if (needsFlush) ctx.flush();

        int curSent = view.sent.size(), curQueue = queue.size() + pending.size(), curRefresh = refresh.size();
        if (curSent != statSent) statSent = curSent;
        if (curQueue != statQueue) statQueue = curQueue;
        if (curRefresh != statRefresh) statRefresh = curRefresh;
        boolean idle = queue.isEmpty() && refresh.isEmpty() && pending.isEmpty() && cursor >= end
            && link.outstanding() == 0 && !view.hasPendingEvents();
        sleepUntil = idle ? view.nextDueNanos() : 0;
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
                    if (hasSent && view.sent.remove(pos) != Long.MIN_VALUE) unloadScratch.add(pos);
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

    private int drain(ChannelHandlerContext ctx, ChannelHandlerContext target, boolean preframed,
                      boolean air, int remaining, long now, long deadline) {
        int sent = 0;
        var channel = ctx.channel();
        var encoder = source.encoder;
        var emptyFrame = encoder.emptyFrame;
        boolean raw = emptyFrame.threshold() < 0;
        var registryAccess = target == null ? encoder.registryAccess() : null;
        byte[] forgetPrefix = preframed ? encoder.forgetFramedPrefix : encoder.forgetPrefix;
        var it = view.queue.long2ObjectEntrySet().fastIterator();
        while (remaining > 0 && it.hasNext()) {
            if (!channel.isWritable()) break;
            var entry = it.next();
            var future = entry.getValue();
            if (!future.isDone()) continue;
            var frame = future.isCompletedExceptionally() ? null : future.getNow(null);
            long pos = entry.getLongKey();
            if (frame == null) { view.schedule(pos, source.retryDeadline(pos, now)); it.remove(); continue; }
            boolean isAir = frame.fingerprint() == ChunkFrame.AIR;
            if (isAir != air) { if (isAir) drainSawAir = true; continue; }
            long prevFp = view.sent.get(pos);
            if (prevFp == frame.fingerprint()) { it.remove(); continue; }

            if (sent > 0 && frame.isSynthetic()
                && channel.bytesBeforeUnwritable() < SYNTHETIC_LOW_HEADROOM_BYTES) continue;

            var tpl = frame.template();
            var directTarget = (air && tpl == null) ? null : target;
            int bytes = directTarget == null ? frame.bytes()
                : tpl != null ? (preframed ? tpl.framedBytes() : tpl.bytes())
                : (preframed ? frame.wire().length : frame.wireBodyLength());
            if (!personal.spend(bytes, now)) return -1;
            if (claimedGlobal < bytes) {
                int need = bytes - claimedGlobal, batch = Math.max(need, GLOBAL_CLAIM_BATCH);
                if (deps.globalBucket().spend(batch, now)) claimedGlobal += batch;
                else if (deps.globalBucket().spend(need, now)) claimedGlobal += need;
                else { personal.refund(bytes); return -1; }
            }
            claimedGlobal -= bytes;
            if (air && prevFp != Long.MIN_VALUE) NmsTransport.DirectBinding.unloadSingle(ctx, target, forgetPrefix, pos);
            if (directTarget != null) {
                var buf = ctx.alloc().ioBuffer(bytes, bytes);
                try {
                    if (tpl != null) directTarget.write(preframed ? tpl.writeFramed(buf, ChunkKeys.x(pos), ChunkKeys.z(pos))
                        : tpl.write(buf, ChunkKeys.x(pos), ChunkKeys.z(pos)));
                    else if (preframed) directTarget.write(buf.writeBytes(frame.wire()));
                    else directTarget.write(buf.writeBytes(frame.wire(), frame.wireOffset(), bytes));
                } catch (Throwable t) { buf.release(); throw t; }
                deps.directSends().increment();
            } else {
                if (registryAccess == null) registryAccess = encoder.registryAccess();
                ctx.write(frame.resolvePacket(registryAccess, ChunkKeys.x(pos), ChunkKeys.z(pos)));
                deps.fallbackSends().increment();
            }
            link.sent(raw ? (air ? 256 : Math.max(256, bytes >>> 3)) : bytes, now);
            deps.wireBytes().add(bytes);
            (air ? deps.airSends() : deps.realSends()).increment();
            view.markSent(pos, frame.fingerprint(), frame.exact());
            it.remove();
            remaining--;
            sent++;
            if (remaining > 0 && (!channel.isWritable() || !link.allows(now))) break;
            if (sent >= 16 && (sent & 15) == 15 && System.nanoTime() - deadline >= 0) break;
        }
        return sent;
    }
}
