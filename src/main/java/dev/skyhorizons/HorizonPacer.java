package dev.skyhorizons;

import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.world.level.ChunkPos;

// All view state belongs to one connection's EventLoop.
final class HorizonPacer {
    static final class Budget {
        private final long rate;
        private double tokens;
        private long last;
        private boolean initialized;
        Budget(long rate) { this.rate = rate; }

        synchronized boolean spend(int bytes, long now) {
            if (!initialized) {
                initialized = true;
                tokens = rate / 20.0;
                last = now;
            } else if (now - last > 0) {
                tokens = Math.min(Math.max(rate, 2_097_152), tokens + (now - last) * (rate / 1e9));
                last = now;
            }
            if (bytes > tokens) return false;
            tokens -= bytes;
            return true;
        }
    }

    private final SkyHorizons plugin;
    private final Budget personal;
    final ChunkView view = new ChunkView();
    DirectPath direct;
    private ChunkSource source;
    private int cursor;

    HorizonPacer(SkyHorizons plugin) {
        this.plugin = plugin;
        personal = new Budget(plugin.settings.playerRate());
    }

    static long key(int x, int z) { return (x & 0xffffffffL) | ((long) z << 32); }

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
        source = null;
    }

    private static void unload(ChannelHandlerContext ctx, long pos) {
        ctx.write(new ClientboundForgetLevelChunkPacket(new ChunkPos((int) pos, (int) (pos >> 32))));
    }

    void tick(ChannelHandlerContext ctx, ChunkSource world, int x, int z, int distance, int vanilla) {
        if (world == null || world.closed || distance <= vanilla) {
            if (source != null) {
                reset(ctx, false);
                ctx.flush();
            }
            return;
        }
        long now = System.nanoTime();
        if (source != world || x != view.x || z != view.z || distance != view.radius || vanilla != view.inner) {
            if (source != null && source != world) reset(ctx, true);
            view.move(x, z, distance, vanilla);
            if (source == null) world.watch(view);
            source = world;
            for (var it = view.sent.keySet().iterator(); it.hasNext();) {
                long pos = it.nextLong();
                if (view.distance(pos) > distance) {
                    unload(ctx, pos);
                    it.remove();
                }
            }
            cursor = (vanilla * 2 + 1) * (vanilla * 2 + 1);
        }
        if (!ctx.channel().isWritable()) {
            ctx.flush();
            return;
        }
        view.collect(now);
        var queue = view.queue;
        var refresh = view.refresh;
        int end = (2 * distance + 1) * (2 * distance + 1);
        int limit = Math.max(48, plugin.settings.real() + plugin.settings.air());
        while (!refresh.isEmpty() && queue.size() < limit) {
            long pos = refresh.firstLong();
            var result = source.request(pos, now);
            if (result == null) break;
            queue.put(pos, result);
            refresh.removeFirstLong();
        }
        for (int i = 0; i < 256 && cursor < end && queue.size() < limit; i++) {
            long pos = spiral(x, z, cursor);
            if (view.missing(pos)) {
                var result = source.request(pos, now);
                if (result == null) break;
                queue.put(pos, result);
            }
            cursor++;
        }
        if (!queue.isEmpty()) {
            var path = direct == null ? null : direct.compressor(source.encoder.empty.threshold());
            if (drain(ctx, path, false, plugin.settings.real(), now))
                drain(ctx, source.encoder.compressedAir == null ? null : path, true, plugin.settings.air(), now);
        }
        ctx.flush();
    }

    private boolean drain(ChannelHandlerContext ctx, ChannelHandlerContext compressor, boolean air, int remaining, long now) {
        var it = view.queue.long2ObjectEntrySet().fastIterator();
        while (remaining > 0 && it.hasNext() && ctx.channel().isWritable()) {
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
            var template = source.encoder.compressedAir;
            if (air && compressor == null && !PacketAccess.MODERN && frame == source.encoder.empty) {
                var prepared = source.prepareLegacy(pos);
                if (prepared == null) break;
                entry.setValue(prepared);
                remaining--;
                continue;
            }
            int bytes = compressor == null ? frame.bytes() : air ? template.bytes() : frame.compressed().length;
            // Save up for a large island packet instead of consuming its budget on small air packets.
            if (!personal.spend(bytes, now)) return false;
            if (!plugin.global.spend(bytes, now)) {
                personal.tokens += bytes;
                return false;
            }
            if (compressor != null) {
                var buf = ctx.alloc().ioBuffer(bytes, bytes);
                compressor.write(air ? template.write(buf, (int) pos, (int) (pos >> 32)) : buf.writeBytes(frame.compressed()));
            } else ctx.write(air && PacketAccess.MODERN
                ? PacketAccess.move(frame.packet(), (int) pos, (int) (pos >> 32)) : frame.packet());
            view.sent.put(pos, frame.fingerprint());
            it.remove();
            remaining--;
        }
        return true;
    }
}
