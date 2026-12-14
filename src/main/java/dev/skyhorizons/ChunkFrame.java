package dev.skyhorizons;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;

import java.util.zip.CRC32;
import java.util.zip.CRC32C;
import java.util.zip.Deflater;

record ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, byte[] compressed, long fingerprint) {
    static final long AIR = 0, NATIVE = 1;

    static long fingerprint(ByteBuf data) {
        var crc = new CRC32();
        var crcC = new CRC32C();
        crc.update(data.nioBuffer());
        crcC.update(data.nioBuffer());
        long hash = crc.getValue() << 32 | crcC.getValue();
        return hash == AIR || hash == NATIVE ? hash | Long.MIN_VALUE : hash;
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
