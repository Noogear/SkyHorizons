package dev.skyhorizons;

import io.netty.channel.ChannelHandlerContext;
import it.unimi.dsi.fastutil.longs.*;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.world.level.ChunkPos;

import java.util.concurrent.CompletableFuture;

// All view state belongs to one connection's EventLoop.
final class HorizonPacer {
    static final class Budget {
        private final long rate;
        private double tokens;
        private long last;
        Budget(long rate) { this.rate = rate; }

        synchronized boolean spend(int bytes, long now) {
            if (last == 0) tokens = rate / 20.0;
            else tokens = Math.min(Math.max(rate, 2_097_152), tokens + Math.max(0, now - last) * (rate / 1e9));
            last = Math.max(now, last);
            if (bytes > tokens) return false;
            tokens -= bytes;
            return true;
        }
    }

    private final SkyHorizons plugin;
    private final Budget personal;
    private final LongSet nativeChunks = new LongOpenHashSet();
    private final Long2LongOpenHashMap sent = new Long2LongOpenHashMap();
    private final Long2ObjectLinkedOpenHashMap<CompletableFuture<ChunkFrame>> queue = new Long2ObjectLinkedOpenHashMap<>();
    DirectPath direct;
    private ChunkSource source;
    private int cx, cz, radius, inner, cursor;
    private long revisit;
    private boolean filling;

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

    private int distance(long pos) {
        return Math.max(Math.abs((int) pos - cx), Math.abs((int) (pos >> 32) - cz));
    }

    void nativeChunk(long pos) {
        nativeChunks.add(pos);
        sent.remove(pos);
        queue.remove(pos);
    }

    boolean forget(long pos) {
        nativeChunks.remove(pos);
        if (source == null || source.closed || distance(pos) > radius) return false;
        sent.put(pos, 0);
        return true;
    }

    void reset(ChannelHandlerContext ctx, boolean dimension) {
        if (dimension) nativeChunks.clear();
        else for (var it = sent.keySet().iterator(); it.hasNext();) unload(ctx, it.nextLong());
        sent.clear();
        queue.clear();
        source = null;
        revisit = 0;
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
        if (source != world || x != cx || z != cz || distance != radius || vanilla != inner) {
            if (source != null && source != world) reset(ctx, true);
            source = world;
            cx = x;
            cz = z;
            radius = distance;
            inner = vanilla;
            for (var it = sent.keySet().iterator(); it.hasNext();) {
                long pos = it.nextLong();
                if (distance(pos) > radius) {
                    unload(ctx, pos);
                    it.remove();
                }
            }
            queue.clear();
            revisit = 0;
            filling = true;
        }
        if (!ctx.channel().isWritable()) {
            ctx.flush();
            return;
        }
        if (revisit == 0 || now >= revisit) {
            cursor = (inner * 2 + 1) * (inner * 2 + 1);
            revisit = Long.MAX_VALUE;
        }
        int end = (2 * radius + 1) * (2 * radius + 1);
        int limit = Math.max(48, plugin.settings.real() + plugin.settings.air());
        for (int i = 0; i < 256 && cursor < end && queue.size() < limit; i++) {
            long pos = spiral(cx, cz, cursor);
            if (!nativeChunks.contains(pos) && (!filling || sent.get(pos) == 0)) {
                var result = source.request(pos, now);
                if (result == null) break;
                queue.put(pos, result);
            }
            cursor++;
        }
        if (cursor >= end && queue.isEmpty() && revisit == Long.MAX_VALUE) {
            filling = false;
            revisit = now + 5_000_000_000L;
        }
        if (!queue.isEmpty()) {
            var path = direct == null ? null : direct.compressor(source.encoder.empty.threshold());
            if (drain(ctx, path, false, plugin.settings.real(), now))
                drain(ctx, source.encoder.compressedAir == null ? null : path, true, plugin.settings.air(), now);
        }
        ctx.flush();
    }

    private boolean drain(ChannelHandlerContext ctx, ChannelHandlerContext compressor, boolean air, int remaining, long now) {
        var it = queue.long2ObjectEntrySet().fastIterator();
        while (remaining > 0 && it.hasNext() && ctx.channel().isWritable()) {
            var entry = it.next();
            var future = entry.getValue();
            if (!future.isDone()) continue;
            var frame = future.isCompletedExceptionally() ? null : future.getNow(null);
            if (frame == null) {
                it.remove();
                continue;
            }
            if ((frame.id() == source.encoder.empty.id()) != air) continue;
            long pos = entry.getLongKey();
            if (sent.get(pos) == frame.id()) {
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
            sent.put(pos, frame.id());
            it.remove();
            remaining--;
        }
        return true;
    }
}
