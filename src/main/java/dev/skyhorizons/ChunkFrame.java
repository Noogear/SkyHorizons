package dev.skyhorizons;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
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
}
