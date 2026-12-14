package dev.skyhorizons;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import java.util.zip.Adler32;
import java.util.zip.Deflater;

// Pre-serialized empty chunk template: either a raw packet frame (threshold < 0) or a single zlib stream
// (stored block for packet id + coordinates followed by a static final DEFLATE block).
final class EmptyTemplate {
    private final byte[] wire;
    private final int coordinates, suffixLength, start;
    private final long checksum;
    private final boolean raw;

    static EmptyTemplate raw(ByteBuf data, int idLength) {
        byte[] rawBytes = new byte[data.readableBytes()];
        data.getBytes(data.readerIndex(), rawBytes);
        return new EmptyTemplate(rawBytes, idLength);
    }

    private EmptyTemplate(byte[] rawBytes, int idLength) {
        this.wire = rawBytes;
        this.coordinates = idLength;
        this.suffixLength = 0;
        this.start = 0;
        this.checksum = 0;
        this.raw = true;
    }

    EmptyTemplate(ByteBuf data, int idLength) {
        this(data, idLength, Deflater.BEST_COMPRESSION);
    }

    EmptyTemplate(ByteBuf data, int idLength, int compressionLevel) {
        this.raw = false;
        int prefix = idLength + 8;
        suffixLength = data.readableBytes() - prefix;
        var adler = new Adler32();
        adler.update(data.nioBuffer(prefix, suffixLength));
        checksum = adler.getValue();
        var buf = Unpooled.buffer();
        try (var zlib = new Deflater(compressionLevel, true)) {
            int size = data.readableBytes();
            while (size >= 128) {
                buf.writeByte(size | 128);
                size >>>= 7;
            }
            buf.writeByte(size).writeShort(0x7801).writeByte(0).writeShortLE(prefix).writeShortLE(~prefix);
            start = buf.writerIndex();
            buf.writeBytes(data, 0, prefix);
            coordinates = buf.writerIndex() - 8;
            zlib.setInput(data.nioBuffer(prefix, suffixLength));
            zlib.finish();
            var block = new byte[4096];
            while (!zlib.finished()) buf.writeBytes(block, 0, zlib.deflate(block));
            wire = new byte[buf.readableBytes()];
            buf.readBytes(wire);
        } finally {
            buf.release();
        }
    }

    boolean isRaw() { return raw; }

    int bytes() { return raw ? wire.length : wire.length + 4; }

    ByteBuf write(ByteBuf out, int x, int z) {
        int base = out.writerIndex();
        out.writeBytes(wire).setInt(base + coordinates, x).setInt(base + coordinates + 4, z);
        if (raw) return out;
        // RFC 1950 Adler-32 concatenation, including the id before the two coordinates.
        int a = 1, b = 0;
        for (int i = base + start; i < base + coordinates + 8; i++) {
            a += out.getUnsignedByte(i);
            b += a;
        }
        long sum = (checksum & 65535) + a - 1;
        long weighted = (checksum >>> 16) + b + (long) suffixLength * (a - 1);
        return out.writeInt((int) ((weighted % 65521 << 16) | sum % 65521));
    }
}
