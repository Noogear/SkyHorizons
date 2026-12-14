package dev.skyhorizons;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.socket.SocketChannel;
import net.minecraft.network.*;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;

import java.util.zip.Deflater;

record ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, byte[] compressed, long id) {
    private static final java.util.concurrent.atomic.AtomicLong IDS = new java.util.concurrent.atomic.AtomicLong();
    ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, byte[] compressed) {
        this(packet, bytes, threshold, compressed, IDS.incrementAndGet());
    }
    int weight() { return bytes + (compressed == null ? 0 : compressed.length) + 256; }

    static byte[] compress(ByteBuf data, int threshold) {
        if (threshold < 0) return null;
        int size = data.readableBytes();
        var dst = new FriendlyByteBuf(Unpooled.buffer());
        try {
            if (size < threshold) {
                dst.writeVarInt(0);
                dst.writeBytes(data, data.readerIndex(), size);
            } else {
                dst.writeVarInt(size);
                try (Deflater zlib = new Deflater(Deflater.BEST_SPEED)) {
                    zlib.setInput(data.nioBuffer());
                    zlib.finish();
                    byte[] block = new byte[8192];
                    while (!zlib.finished()) dst.writeBytes(block, 0, zlib.deflate(block));
                }
            }
            byte[] result = new byte[dst.readableBytes()];
            dst.readBytes(result);
            return result;
        } finally {
            dst.release();
        }
    }

    ChannelHandlerContext direct(ChannelHandlerContext bridge) {
        if (threshold < 0 || !(bridge.channel() instanceof SocketChannel)) return null;
        var pipeline = bridge.pipeline();
        var compression = pipeline.context("compress");
        if (compression == null || compression.executor() != bridge.executor()
            || compression.handler().getClass() != CompressionEncoder.class
            || ((CompressionEncoder) compression.handler()).getThreshold() != threshold) return null;
        boolean found = false, encoded = false;
        for (var item : pipeline) {
            if (!found) {
                found = item.getValue() == compression.handler();
                continue;
            }
            if (item.getValue() == bridge.handler()) return encoded ? compression : null;
            var type = item.getValue().getClass();
            if (pipeline.context(item.getKey()).executor() != bridge.executor()) return null;
            if (!encoded && type == PacketEncoder.class && item.getKey().equals("encoder")) encoded = true;
            else if (!encoded || !(type == PacketBundleUnpacker.class ||
                (item.getKey().equals("hackfix") && type.getEnclosingClass() == Connection.class))) return null;
        }
        return null;
    }
}
