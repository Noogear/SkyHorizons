package dev.skyhorizons.stream;

import dev.skyhorizons.SkyHorizons;
import dev.skyhorizons.chunk.ChunkFrame;
import dev.skyhorizons.chunk.ChunkSource;
import dev.skyhorizons.farplayer.FarPlayerTracker;
import dev.skyhorizons.nms.PacketAccess;

import io.netty.channel.ChannelHandlerContext;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;

// All view state belongs to one connection's EventLoop.
public final class HorizonPacer {
    // Per-player EventLoop time-slice budget (2.5 ms) to prevent shared Netty thread stalls.
    static final long MAX_TICK_NANOS = 4_000_000L;
    public static final class Budget {
        private static final int FP_SHIFT = 10; // 1/1024 byte fixed-point precision
        private final long initialFp;
        private final long maxFp;
        private final double fpPerNs;
        private final AtomicLong tokensFp = new AtomicLong();
        private final AtomicLong lastRefillNs = new AtomicLong();
        private volatile boolean initialized;

        public Budget(long rate) {
            this.initialFp = (long) ((rate / 20.0) * (1 << FP_SHIFT));
            this.maxFp = Math.max(rate, 2_097_152L) << FP_SHIFT;
            this.fpPerNs = (rate * (double) (1 << FP_SHIFT)) * 1e-9;
        }

        private synchronized void initOnce(long now) {
            if (initialized) return;
            tokensFp.set(initialFp);
            lastRefillNs.set(now);
            initialized = true;
        }

        boolean spend(int bytes, long now) {
            if (!initialized) initOnce(now);
            long need = (long) bytes << FP_SHIFT;
            while (true) {
                long cur = tokensFp.get();
                if (cur >= need) {
                    if (tokensFp.compareAndSet(cur, cur - need)) return true;
                    continue;
                }
                long prev = lastRefillNs.get();
                long delta = now - prev;
                if (delta <= 0L) return false;
                long add = (long) (delta * fpPerNs);
                if (add <= 0L) return false;
                if (lastRefillNs.compareAndSet(prev, now)) {
                    long updated = tokensFp.accumulateAndGet(add, (c, a) -> Math.min(maxFp, c + a));
                    if (updated < need) return false;
                }
            }
        }

        void refund(int bytes) {
            long add = (long) bytes << FP_SHIFT;
            tokensFp.accumulateAndGet(add, (c, a) -> Math.min(maxFp, c + a));
        }
    }

    // Single-threaded Netty EventLoop token bucket (zero atomic CAS, zero synchronization).
    private static final class LocalBudget {
        private static final int FP_SHIFT = 10;
        private final long initialFp;
        private final long maxFp;
        private final double fpPerNs;
        private long tokensFp;
        private long lastRefillNs;
        private boolean initialized;

        LocalBudget(long rate) {
            this.initialFp = (long) ((rate / 20.0) * (1 << FP_SHIFT));
            this.maxFp = Math.max(rate, 2_097_152L) << FP_SHIFT;
            this.fpPerNs = (rate * (double) (1 << FP_SHIFT)) * 1e-9;
        }

        boolean spend(int bytes, long now) {
            if (!initialized) {
                tokensFp = initialFp;
                lastRefillNs = now;
                initialized = true;
            }
            long need = (long) bytes << FP_SHIFT;
            if (tokensFp >= need) {
                tokensFp -= need;
                return true;
            }
            long delta = now - lastRefillNs;
            if (delta <= 0L) return false;
            long add = (long) (delta * fpPerNs);
            if (add <= 0L) return false;
            lastRefillNs = now;
            tokensFp = Math.min(maxFp, tokensFp + add);
            if (tokensFp < need) return false;
            tokensFp -= need;
            return true;
        }

        void refund(int bytes) {
            tokensFp = Math.min(maxFp, tokensFp + ((long) bytes << FP_SHIFT));
        }
    }

    static final int GLOBAL_CLAIM_BATCH = 32 * 1024;
    static final long SYNTHETIC_LOW_HEADROOM_BYTES = 16 * 1024L;
    private final SkyHorizons plugin;
    private LocalBudget personal;
    private int claimedGlobal;
    private boolean drainSawAir;
    final LinkPacer link = new LinkPacer();
    final ChunkView view = new ChunkView();
    final LongPredicate chunkLoaded = view::hasChunk;
    DirectPath direct;
    private static final int MAX_INCREMENTAL_STEP = 4;
    private volatile ChunkSource source;
    private long[] order;
    private int originX, originZ;
    private int cursor;
    private int pullCounter;
    private final LongLinkedOpenHashSet pending = new LongLinkedOpenHashSet(256);
    private final LongArrayList unloadScratch = new LongArrayList(128);
    private volatile long sleepUntil;
    private volatile int lastX, lastZ, lastDistance, lastVanilla;
    private volatile int statSent, statQueue, statRefresh;

    HorizonPacer(SkyHorizons plugin) {
        this.plugin = plugin;
        personal = new LocalBudget(plugin.settings.effectivePlayerRate(plugin.isRawMode()));
    }

    void updateRate(long rate) {
        personal = new LocalBudget(rate);
    }

    void wake() {
        sleepUntil = 0;
    }

    boolean canSkipTick(ChunkSource world, int x, int z, int distance, int vanilla) {
        long until = sleepUntil;
        if (until == 0 || view.woken) return false;
        if (world != source || x != lastX || z != lastZ || distance != lastDistance || vanilla != lastVanilla) return false;
        return until == Long.MAX_VALUE || System.nanoTime() - until < 0;
    }

    void notifyRefresh(long pos, boolean immediate) {
        var world = source;
        if (world == null || world.closed) return;
        int cx = (int) pos, cz = (int) (pos >> 32);
        if (immediate) world.enqueueInvalidateFromNetwork(cx, cz);
        else world.enqueueDirtyFromNetwork(cx, cz);
    }

    void notifyBlockChange(int bx, int by, int bz, BlockState state) {
        var world = source;
        if (world == null || world.closed || state == null) return;
        int cx = bx >> 4, cz = bz >> 4, sy = by >> 4;
        short local = (short) (((bx & 15) << 8) | ((bz & 15) << 4) | (by & 15));
        world.enqueueBlockDelta(cx, cz, sy, local, state);
    }

    void notifySectionChange(int cx, int cz, int sy, short[] positions, BlockState[] states) {
        var world = source;
        if (world == null || world.closed || positions == null || states == null) return;
        world.enqueueSectionDelta(cx, cz, sy, positions, states);
    }

    void bindDeltaSink(io.netty.channel.ChannelHandlerContext ctx) {
        view.deltaSink = (chunkPos, packets) -> {
            if (ctx.isRemoved() || !ctx.channel().isActive()) return;
            ctx.executor().execute(() -> {
                if (ctx.isRemoved() || !ctx.channel().isWritable() || !view.hasDeliveredHorizon(chunkPos)) return;
                for (Object packet : packets) ctx.write(packet);
                ctx.flush();
            });
        };
    }

    public static long key(int x, int z) { return (x & 0xffffffffL) | ((long) z << 32); }

    static long spiral(int x, int z, int i) {
        if (i == 0) return key(x, z);
        int r = ((int) Math.sqrt(i) + 1) / 2;
        int step = i - (2 * r - 1) * (2 * r - 1);
        int side = step / (2 * r), offset = step % (2 * r);
        return switch (side) {
            case 0 -> key(x - r + offset, z - r);
            case 1 -> key(x + r, z - r + offset);
            case 2 -> key(x + r - offset, z + r);
            default -> key(x - r, z + r - offset);
        };
    }

    void reset(ChannelHandlerContext ctx, boolean dimension) {
        var world = source;
        if (world != null) world.unwatch(view);
        if (!dimension) {
            if (claimedGlobal > 0) {
                plugin.global.refund(claimedGlobal);
                claimedGlobal = 0;
            }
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
        originX = originZ = 0;
        cursor = 0;
        pullCounter = 0;
        pending.clear();
        clearUnloadScratch();
        statSent = statQueue = statRefresh = 0;
        sleepUntil = 0;
    }

    int statSent() { return statSent; }
    int statQueue() { return statQueue; }
    int statRefresh() { return statRefresh; }
    String worldName() { var s = source; return s == null ? "none" : s.level.getWorld().getName(); }
    String pathMode() {
        var d = direct;
        if (d == null) return "fallback";
        if (d.isPreframed()) return d.isCompressed() ? "direct(z+f)" : "direct(raw+f)";
        return d.isCompressed() ? "direct(z)" : "direct(raw)";
    }

    private static void unload(ChannelHandlerContext ctx, ChannelHandlerContext directTarget, byte[] forgetPrefix, long pos) {
        if (directTarget != null && forgetPrefix != null) {
            int len = forgetPrefix.length + 8;
            var buf = ctx.alloc().ioBuffer(len, len);
            try {
                buf.writeBytes(forgetPrefix);
                buf.writeLong(pos);
                directTarget.write(buf);
            } catch (Throwable t) {
                buf.release();
                throw t;
            }
            return;
        }
        ctx.write(new ClientboundForgetLevelChunkPacket(new ChunkPos((int) pos, (int) (pos >> 32))));
    }

    private static final int UNLOAD_BATCH_LIMIT_BYTES = 4096;

    // Coalesces multiple preframed forget-chunk packets into pooled ByteBuf chunks (<= 4 KiB each),
    // eliminating per-chunk pooled allocator traffic and Netty pipeline write() traversals on bursts.
    // Non-preframed paths still traverse Varint21LengthFieldPrepender, so they must emit one ByteBuf per packet.
    private void unloadPositions(ChannelHandlerContext ctx, ChunkSource world, LongArrayList positions) {
        if (positions.isEmpty()) return;
        var path = (direct != null && world != null && world.encoder.forgetPrefix != null)
            ? direct.target(world.encoder.empty.threshold()) : null;
        boolean preframed = path != null && direct.isPreframed();
        byte[] prefix = path != null
            ? (preframed ? world.encoder.forgetFramedPrefix : world.encoder.forgetPrefix) : null;
        unloadBatch(ctx, path, preframed, prefix, positions);
    }

    private void clearUnloadScratch() {
        unloadScratch.clear();
        if (unloadScratch.elements().length > 256) unloadScratch.trim(128);
    }

    public static void unloadBatch(ChannelHandlerContext ctx, ChannelHandlerContext directTarget,
                                   boolean preframed, byte[] forgetPrefix, LongArrayList positions) {
        int count = positions.size();
        if (count == 0) return;
        if (count == 1 || !preframed || directTarget == null || forgetPrefix == null) {
            for (int i = 0; i < count; i++) {
                unload(ctx, directTarget, forgetPrefix, positions.getLong(i));
            }
            return;
        }
        int frameLen = forgetPrefix.length + 8;
        int maxPerBuf = Math.max(1, UNLOAD_BATCH_LIMIT_BYTES / frameLen);
        int i = 0;
        while (i < count) {
            int batch = Math.min(maxPerBuf, count - i);
            int totalBytes = batch * frameLen;
            var buf = ctx.alloc().ioBuffer(totalBytes, totalBytes);
            try {
                for (int end = i + batch; i < end; i++) {
                    buf.writeBytes(forgetPrefix);
                    buf.writeLong(positions.getLong(i));
                }
                directTarget.write(buf);
            } catch (Throwable t) {
                buf.release();
                throw t;
            }
        }
    }

    void tick(ChannelHandlerContext ctx, ChunkSource world, int x, int z, int playerBlockX, int playerBlockY, int playerBlockZ, int distance, int vanilla, double moveDx, double moveDz, FarPlayerTracker farPlayers) {
        lastX = x;
        lastZ = z;
        lastDistance = distance;
        lastVanilla = vanilla;

        if (world == null || world.closed || distance <= vanilla) {
            if (source != null) {
                reset(ctx, false);
                ctx.flush();
            }
            sleepUntil = Long.MAX_VALUE;
            return;
        }

        boolean needsFlush = false;
        boolean moved = source != world || x != view.x || z != view.z || distance != view.radius || vanilla != view.inner;
        if (moved) {
            boolean worldChanged = source != world;
            int oldX = view.x, oldZ = view.z;
            int oldRadius = view.radius, oldRetain = view.retainRadius, oldVanilla = view.inner;
            int maxStep = Math.max(Math.abs(x - oldX), Math.abs(z - oldZ));
            boolean incremental = source != null && !worldChanged
                && distance == oldRadius && vanilla == oldVanilla
                && maxStep > 0 && maxStep <= MAX_INCREMENTAL_STEP;

            if (worldChanged && source != null) reset(ctx, true);
            view.move(x, z, distance, vanilla);
            if (source == null) world.watch(view);
            source = world;
            world.enqueueUndergroundScan(playerBlockX, playerBlockY, playerBlockZ, vanilla, distance);

            int retainRadius = distance + ChunkOrder.UNLOAD_MARGIN;
            if (incremental) {
                int curX = oldX, curZ = oldZ;
                boolean singleStep = maxStep == 1;
                boolean checkEnterInner = distance <= vanilla + 1;
                boolean checkNativeBounds = !singleStep || distance < vanilla + 2;
                while (curX != x || curZ != z) {
                    int sx = Integer.compare(x, curX);
                    int sz = Integer.compare(z, curZ);
                    int nextX = curX + sx;
                    int nextZ = curZ + sz;

                    // 1. O(R) trailing crescent unload outside retainRadius (R + UNLOAD_MARGIN)
                    boolean hasSent = !view.sent.isEmpty();
                    boolean hasPending = !pending.isEmpty();
                    if (hasSent || hasPending) {
                        long[] exitOffsets = ChunkOrder.enterOffsets(oldRetain, -sx, -sz);
                        for (int i = 0, len = exitOffsets.length; i < len; i++) {
                            long off = exitOffsets[i];
                            int px = curX + (int) off;
                            int pz = curZ + (int) (off >> 32);
                            if (!singleStep && ChunkOrder.within(px - x, pz - z, retainRadius)) continue;
                            long pos = key(px, pz);
                            if (hasPending) pending.remove(pos);
                            if (hasSent && view.sent.remove(pos) != Long.MIN_VALUE) {
                                unloadScratch.add(pos);
                            }
                        }
                    }

                    // 2. O(R) leading crescent load inside loadRadius (R)
                    long[] enterOffsets = ChunkOrder.enterOffsets(distance, sx, sz);
                    for (int i = 0, len = enterOffsets.length; i < len; i++) {
                        long off = enterOffsets[i];
                        int px = nextX + (int) off;
                        int pz = nextZ + (int) (off >> 32);
                        if (!singleStep && !ChunkOrder.within(px - x, pz - z, distance)) continue;
                        if (checkEnterInner && ChunkOrder.inNativeRange(px - x, pz - z, vanilla)) continue;
                        long pos = key(px, pz);
                        if (view.missing(pos)) pending.add(pos);
                    }

                    // 3. O(r_native) native-exit backfill to prevent holes if Paper skipped a chunk before it left native range
                    long[] nativeExit = ChunkOrder.nativeExitOffsets(vanilla, sx, sz);
                    for (int i = 0, len = nativeExit.length; i < len; i++) {
                        long off = nativeExit[i];
                        int px = curX + (int) off;
                        int pz = curZ + (int) (off >> 32);
                        if (checkNativeBounds && (!ChunkOrder.within(px - x, pz - z, distance)
                            || ChunkOrder.inNativeRange(px - x, pz - z, vanilla))) continue;
                        long pos = key(px, pz);
                        if (view.missing(pos)) pending.add(pos);
                    }

                    curX = nextX;
                    curZ = nextZ;
                }
            } else {
                pending.clear();
                if (!view.sent.isEmpty()) {
                    for (var it = view.sent.keySet().iterator(); it.hasNext();) {
                        long pos = it.nextLong();
                        if (!ChunkOrder.within((int) pos - x, (int) (pos >> 32) - z, retainRadius)) {
                            unloadScratch.add(pos);
                            it.remove();
                        }
                    }
                }
                originX = x;
                originZ = z;
                order = ChunkOrder.offsets(distance, ChunkOrder.direction(moveDx, moveDz));
                cursor = ChunkOrder.startCursor(order, vanilla);
            }

            if (!unloadScratch.isEmpty()) {
                unloadPositions(ctx, world, unloadScratch);
                view.removeExactSentBatch(unloadScratch);
                clearUnloadScratch();
                needsFlush = true;
                if (farPlayers != null && farPlayers.hasActiveReplicas()) {
                    farPlayers.evictWithoutChunk(ctx, chunkLoaded);
                }
            }
        }

        if (!ctx.channel().isWritable()) {
            ctx.flush();
            sleepUntil = 0;
            return;
        }

        long now = System.nanoTime();
        link.tick(now);
        view.collect(now);
        var queue = view.queue;
        var refresh = view.refresh;
        int end = order != null ? order.length : 0;
        int limit = Math.max(48, plugin.settings.real() + plugin.settings.air());

        long deadline = now + MAX_TICK_NANOS;
        int refreshOps = 0;
        while (!refresh.isEmpty() && queue.size() < limit) {
            if ((refreshOps & 15) == 15 && System.nanoTime() - deadline >= 0) break;
            long pos = refresh.firstLong();
            var result = source.request(pos, now);
            if (result == null) break;
            queue.put(pos, result);
            refresh.removeFirstLong();
            refreshOps++;
        }
        boolean orderAtOrigin = originX == x && originZ == z;
        for (int i = 0; i < 256 && queue.size() < limit; i++) {
            if (i >= 32 && (i & 31) == 31 && System.nanoTime() - deadline >= 0) break;
            boolean hasPending = !pending.isEmpty();
            boolean hasOrder = cursor < end;
            if (!hasPending && !hasOrder) break;
            // Dual-track 3:1 interleaving: prioritize newly exposed movement chunks without starving initial sweep.
            if (hasPending && (!hasOrder || (pullCounter++ & 3) != 3)) {
                long pos = pending.firstLong();
                int dx = (int) pos - x, dz = (int) (pos >> 32) - z;
                if (ChunkOrder.within(dx, dz, distance) && !ChunkOrder.inNativeRange(dx, dz, vanilla) && view.missing(pos)) {
                    var result = source.request(pos, now);
                    if (result == null) break;
                    queue.put(pos, result);
                }
                pending.removeFirstLong();
            } else {
                long offset = order[cursor];
                int px = originX + (int) offset, pz = originZ + (int) (offset >> 32);
                int dx = px - x, dz = pz - z;
                if ((orderAtOrigin || ChunkOrder.within(dx, dz, distance))
                    && !ChunkOrder.inNativeRange(dx, dz, vanilla)) {
                    long pos = key(px, pz);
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
            var path = direct == null ? null : direct.target(source.encoder.empty.threshold());
            boolean preframed = path != null && direct.isPreframed();
            drainSawAir = false;
            int sentReal = drain(ctx, path, preframed, false, plugin.settings.real(), now, deadline);
            if (sentReal > 0) needsFlush = true;
            if (drainSawAir && sentReal >= 0 && link.allows(now)) {
                int sentAir = drain(ctx, source.encoder.airTemplate == null ? null : path, preframed, true, plugin.settings.air(), now, deadline);
                if (sentAir > 0) needsFlush = true;
            }
        }

        if (link.shouldProbe(now)) {
            ctx.write(new ClientboundPingPacket(link.startProbe(now)));
            needsFlush = true;
        }

        if (needsFlush) ctx.flush();

        int curSent = view.sent.size();
        if (curSent != statSent) statSent = curSent;
        int curQueue = queue.size() + pending.size();
        if (curQueue != statQueue) statQueue = curQueue;
        int curRefresh = refresh.size();
        if (curRefresh != statRefresh) statRefresh = curRefresh;
        boolean idle = queue.isEmpty() && refresh.isEmpty() && pending.isEmpty() && cursor >= end
            && link.outstanding() == 0 && !view.hasPendingEvents();
        sleepUntil = idle ? view.nextDueNanos() : 0;
    }

    // Returns count sent (>= 0), or -1 if throttled by bandwidth/congestion budget.
    private int drain(ChannelHandlerContext ctx, ChannelHandlerContext target, boolean preframed, boolean air, int remaining, long now, long deadline) {
        int sent = 0;
        var channel = ctx.channel();
        var encoder = source.encoder;
        var emptyFrame = encoder.empty;
        var template = encoder.airTemplate;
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
            if (frame == null) {
                view.schedule(pos, source.retryDeadline(pos, now));
                it.remove();
                continue;
            }
            boolean isAir = frame.fingerprint() == ChunkFrame.AIR;
            if (isAir != air) {
                if (isAir) drainSawAir = true;
                continue;
            }
            long prevFp = view.sent.get(pos);
            if (prevFp == frame.fingerprint()) {
                it.remove();
                continue;
            }
            if (air && target == null && !PacketAccess.MODERN && frame == emptyFrame) {
                var prepared = source.prepareLegacy(pos);
                if (prepared == null) break;
                entry.setValue(prepared);
                remaining--;
                continue;
            }
            if (sent > 0 && frame.fingerprint() == ChunkFrame.SYNTHETIC
                && channel.bytesBeforeUnwritable() < SYNTHETIC_LOW_HEADROOM_BYTES) {
                continue;
            }
            int bytes = target == null ? frame.bytes()
                : air ? (preframed ? template.framedBytes() : template.bytes())
                : (preframed ? frame.wire().length : frame.wireBodyLength());
            if (!personal.spend(bytes, now)) return -1;
            if (claimedGlobal < bytes) {
                int need = bytes - claimedGlobal;
                int batch = Math.max(need, GLOBAL_CLAIM_BATCH);
                if (plugin.global.spend(batch, now)) {
                    claimedGlobal += batch;
                } else if (plugin.global.spend(need, now)) {
                    claimedGlobal += need;
                } else {
                    personal.refund(bytes);
                    return -1;
                }
            }
            claimedGlobal -= bytes;
            if (air && prevFp != Long.MIN_VALUE) {
                unload(ctx, target, forgetPrefix, pos);
            }
            if (target != null) {
                var buf = ctx.alloc().ioBuffer(bytes, bytes);
                try {
                    if (air) {
                        target.write(preframed
                            ? template.writeFramed(buf, (int) pos, (int) (pos >> 32))
                            : template.write(buf, (int) pos, (int) (pos >> 32)));
                    } else if (preframed) {
                        target.write(buf.writeBytes(frame.wire()));
                    } else {
                        target.write(buf.writeBytes(frame.wire(), frame.wireOffset(), bytes));
                    }
                } catch (Throwable t) {
                    buf.release();
                    throw t;
                }
                plugin.directSends.increment();
            } else {
                var packet = frame.resolvePacket(registryAccess);
                ctx.write(air && PacketAccess.MODERN
                    ? PacketAccess.move(packet, (int) pos, (int) (pos >> 32)) : packet);
                plugin.fallbackSends.increment();
            }
            int congestionBytes = raw ? (air ? 256 : Math.max(256, bytes >>> 3)) : bytes;
            link.sent(congestionBytes, now);
            plugin.wireBytes.add(bytes);
            if (air) plugin.airSends.increment();
            else plugin.realSends.increment();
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
