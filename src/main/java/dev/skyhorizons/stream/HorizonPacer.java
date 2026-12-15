package dev.skyhorizons.stream;

import dev.skyhorizons.SkyHorizons;
import dev.skyhorizons.chunk.ChunkFrame;
import dev.skyhorizons.chunk.ChunkSource;
import dev.skyhorizons.nms.PacketAccess;

import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.world.level.ChunkPos;

// All view state belongs to one connection's EventLoop.
public final class HorizonPacer {
    public static final class Budget {
        private final double initialTokens;
        private final double maxTokens;
        private final double bytesPerNs;
        private double tokens;
        private long last;
        private boolean initialized;

        public Budget(long rate) {
            this.initialTokens = rate / 20.0;
            this.maxTokens = Math.max(rate, 2_097_152L);
            this.bytesPerNs = rate * 1e-9;
        }

        synchronized boolean spend(int bytes, long now) {
            if (!initialized) {
                initialized = true;
                tokens = initialTokens;
                last = now;
            } else if (now - last > 0) {
                tokens = Math.min(maxTokens, tokens + (now - last) * bytesPerNs);
                last = now;
            }
            if (bytes > tokens) return false;
            tokens -= bytes;
            return true;
        }
    }

    private final SkyHorizons plugin;
    private Budget personal;
    final LinkPacer link = new LinkPacer();
    final ChunkView view = new ChunkView();
    DirectPath direct;
    private volatile ChunkSource source;
    private long[] order;
    private int direction;
    private int cursor;
    private volatile long sleepUntil;
    private volatile int lastX, lastZ, lastDistance, lastVanilla;
    private volatile int statSent, statQueue, statRefresh;

    HorizonPacer(SkyHorizons plugin) {
        this.plugin = plugin;
        personal = new Budget(plugin.settings.effectivePlayerRate(plugin.isRawMode()));
    }

    void updateRate(long rate) {
        personal = new Budget(rate);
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
        if (immediate) world.invalidateFromNetwork(cx, cz);
        else world.dirtyFromNetwork(cx, cz);
    }

    void notifyBlockChange(int bx, int by, int bz) {
        var world = source;
        if (world == null || world.closed) return;
        int cx = bx >> 4, cz = bz >> 4, sy = by >> 4;
        short local = (short) (((bx & 15) << 8) | ((bz & 15) << 4) | (by & 15));
        world.blockChangedFromNetwork(cx, cz, sy, local);
    }

    void notifySectionChange(int cx, int cz, int sy, short[] positions) {
        var world = source;
        if (world == null || world.closed) return;
        world.sectionChangedFromNetwork(cx, cz, sy, positions);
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
        if (source != null) source.unwatch(view);
        if (!dimension) for (var it = view.sent.keySet().iterator(); it.hasNext();) unload(ctx, it.nextLong());
        view.reset(dimension);
        link.reset();
        source = null;
        order = null;
        direction = 0;
        cursor = 0;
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
        return d.isCompressed() ? "direct(z)" : "direct(raw)";
    }

    private static void unload(ChannelHandlerContext ctx, long pos) {
        ctx.write(new ClientboundForgetLevelChunkPacket(new ChunkPos((int) pos, (int) (pos >> 32))));
    }

    void tick(ChannelHandlerContext ctx, ChunkSource world, int x, int z, int distance, int vanilla, int dir) {
        long now = System.nanoTime();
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
            if (source != null && source != world) reset(ctx, true);
            view.move(x, z, distance, vanilla);
            if (source == null) world.watch(view);
            source = world;
            if (!view.sent.isEmpty()) for (var it = view.sent.keySet().iterator(); it.hasNext();) {
                long pos = it.nextLong();
                if (!view.inRadius(pos)) {
                    unload(ctx, pos);
                    view.removeSent(pos);
                    it.remove();
                    needsFlush = true;
                }
            }
            direction = dir;
            order = ChunkOrder.offsets(distance, direction);
            cursor = ChunkOrder.startCursor(order, vanilla);
        } else if (order != null && cursor < order.length && dir != 0 && dir != direction) {
            direction = dir;
            order = ChunkOrder.offsets(distance, direction);
            cursor = ChunkOrder.startCursor(order, vanilla);
        }

        if (!ctx.channel().isWritable()) {
            ctx.flush();
            sleepUntil = 0;
            return;
        }

        link.tick(now);
        view.collect(now);
        var queue = view.queue;
        var refresh = view.refresh;
        int end = order.length;
        int limit = Math.max(48, plugin.settings.real() + plugin.settings.air());

        while (!refresh.isEmpty() && queue.size() < limit) {
            long pos = refresh.firstLong();
            var result = source.request(pos, now);
            if (result == null) break;
            queue.put(pos, result);
            refresh.removeFirstLong();
        }
        for (int i = 0; i < 256 && cursor < end && queue.size() < limit; i++) {
            long offset = order[cursor];
            long pos = key(x + (int) offset, z + (int) (offset >> 32));
            if (!view.inInner(pos) && view.missing(pos)) {
                var result = source.request(pos, now);
                if (result == null) break;
                queue.put(pos, result);
            }
            cursor++;
        }

        if (!queue.isEmpty() && link.allows(now)) {
            var path = direct == null ? null : direct.target(source.encoder.empty.threshold());
            int sentReal = drain(ctx, path, false, plugin.settings.real(), now);
            if (sentReal > 0) needsFlush = true;
            if (sentReal >= 0 && link.allows(now)) {
                int sentAir = drain(ctx, source.encoder.airTemplate == null ? null : path, true, plugin.settings.air(), now);
                if (sentAir > 0) needsFlush = true;
            }
        }

        if (link.shouldProbe(now)) {
            ctx.write(new ClientboundPingPacket(link.startProbe(now)));
            needsFlush = true;
        }

        if (needsFlush) ctx.flush();

        statSent = view.sent.size();
        statQueue = queue.size();
        statRefresh = refresh.size();
        boolean idle = queue.isEmpty() && refresh.isEmpty() && cursor >= end
            && link.outstanding() == 0 && !view.hasPendingEvents();
        sleepUntil = idle ? view.nextDueNanos() : 0;
    }

    // Returns count sent (>= 0), or -1 if throttled by bandwidth/congestion budget.
    private int drain(ChannelHandlerContext ctx, ChannelHandlerContext target, boolean air, int remaining, long now) {
        int sent = 0;
        var channel = ctx.channel();
        var encoder = source.encoder;
        var emptyFrame = encoder.empty;
        var template = encoder.airTemplate;
        boolean raw = emptyFrame.threshold() < 0;
        var registryAccess = target == null ? encoder.registryAccess() : null;
        var it = view.queue.long2ObjectEntrySet().fastIterator();
        while (remaining > 0 && it.hasNext() && channel.isWritable() && link.allows(now)) {
            var entry = it.next();
            var future = entry.getValue();
            if (!future.isDone()) continue;
            var frame = future.isCompletedExceptionally() ? null : future.getNow(null);
            long pos = entry.getLongKey();
            if (frame == null) {
                view.schedule(pos, now + ChunkSource.RETRY);
                it.remove();
                continue;
            }
            if ((frame.fingerprint() == ChunkFrame.AIR) != air) continue;
            if (view.delivered(pos, frame.fingerprint())) {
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
            int bytes = target == null ? frame.bytes() : air ? template.bytes() : frame.wire().length;
            if (!personal.spend(bytes, now)) return -1;
            if (!plugin.global.spend(bytes, now)) {
                personal.tokens += bytes;
                return -1;
            }
            if (target != null) {
                var buf = ctx.alloc().ioBuffer(bytes, bytes);
                try {
                    target.write(air ? template.write(buf, (int) pos, (int) (pos >> 32)) : buf.writeBytes(frame.wire()));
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
        }
        return sent;
    }
}
