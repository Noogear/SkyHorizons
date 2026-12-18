package dev.skyhorizons.codec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.network.VarInt;

import java.util.zip.Adler32;
import java.util.zip.Deflater;

/**
 * Coordinate-patchable pre-framed wire template (Zlib RFC 1950 Adler-32 concatenation or raw).
 * Enables ~50 ns zero-compression chunk materialization for air, flat, and deep-ocean chunks.
 */
public final class PatchableTemplate {
    private final byte[] wire;
    private final int prefixLen;
    private final int bodyBytes;
    private final int framedBytes;
    private final int uncompressedBytes;
    private final int idLength;
    private final int coordinates;
    private final int suffixLength;
    private final int start;
    private final long checksum;
    private final boolean raw;

    public static PatchableTemplate raw(ByteBuf data, int idLength) {
        int bodyLen = data.readableBytes();
        int prefixLen = VarInt.getByteSize(bodyLen);
        byte[] framed = new byte[prefixLen + bodyLen];
        WireCompressor.writeVarInt(framed, bodyLen);
        data.getBytes(data.readerIndex(), framed, prefixLen, bodyLen);
        return new PatchableTemplate(framed, prefixLen, bodyLen, bodyLen, idLength, prefixLen + idLength);
    }

    public static PatchableTemplate uncompressed(ByteBuf data, int idLength) {
        int len = data.readableBytes();
        int bodyLen = len + 1;
        int prefixLen = VarInt.getByteSize(bodyLen);
        byte[] framed = new byte[prefixLen + bodyLen];
        WireCompressor.writeVarInt(framed, bodyLen);
        framed[prefixLen] = 0;
        data.getBytes(data.readerIndex(), framed, prefixLen + 1, len);
        return new PatchableTemplate(framed, prefixLen, bodyLen, len, idLength, prefixLen + 1 + idLength);
    }

    public static PatchableTemplate compressed(ByteBuf data, int idLength, int compressionLevel) {
        return new PatchableTemplate(data, idLength, compressionLevel);
    }

    private PatchableTemplate(byte[] framedBytesArr, int prefixLen, int bodyBytes, int uncompressedBytes, int idLength, int coordinates) {
        this.wire = framedBytesArr;
        this.prefixLen = prefixLen;
        this.bodyBytes = bodyBytes;
        this.framedBytes = prefixLen + bodyBytes;
        this.uncompressedBytes = uncompressedBytes;
        this.idLength = idLength;
        this.coordinates = coordinates;
        this.suffixLength = 0;
        this.start = 0;
        this.checksum = 0;
        this.raw = true;
    }

    private PatchableTemplate(ByteBuf data, int idLength, int compressionLevel) {
        this.raw = false;
        this.uncompressedBytes = data.readableBytes();
        this.idLength = idLength;
        int prefix = idLength + 8;
        this.suffixLength = data.readableBytes() - prefix;
        var adler = new Adler32();
        adler.update(data.nioBuffer(prefix, suffixLength));
        this.checksum = adler.getValue();
        var buf = Unpooled.buffer();
        try (var zlib = new Deflater(compressionLevel, true)) {
            int size = data.readableBytes();
            while (size >= 128) {
                buf.writeByte(size | 128);
                size >>>= 7;
            }
            buf.writeByte(size).writeShort(0x7801).writeByte(0).writeShortLE(prefix).writeShortLE(~prefix);
            int bodyStart = buf.writerIndex();
            buf.writeBytes(data, 0, prefix);
            int bodyCoordinates = buf.writerIndex() - 8;
            zlib.setInput(data.nioBuffer(prefix, suffixLength));
            zlib.finish();
            var block = new byte[4096];
            while (!zlib.finished()) buf.writeBytes(block, 0, zlib.deflate(block));
            int bodyWithoutAdler = buf.readableBytes();
            this.bodyBytes = bodyWithoutAdler + 4;
            this.prefixLen = VarInt.getByteSize(this.bodyBytes);
            this.framedBytes = this.prefixLen + this.bodyBytes;
            this.start = this.prefixLen + bodyStart;
            this.coordinates = this.prefixLen + bodyCoordinates;
            byte[] framed = new byte[this.prefixLen + bodyWithoutAdler];
            WireCompressor.writeVarInt(framed, this.bodyBytes);
            buf.readBytes(framed, this.prefixLen, bodyWithoutAdler);
            this.wire = framed;
        } finally {
            buf.release();
        }
    }

    public boolean isRaw() { return raw; }
    public int bytes() { return bodyBytes; }
    public int framedBytes() { return framedBytes; }
    public int uncompressedBytes() { return uncompressedBytes; }
    public int idLength() { return idLength; }

    public byte[] materializeFramed(int x, int z) {
        byte[] out = new byte[framedBytes];
        System.arraycopy(wire, 0, out, 0, wire.length);
        out[coordinates] = (byte) (x >>> 24);
        out[coordinates + 1] = (byte) (x >>> 16);
        out[coordinates + 2] = (byte) (x >>> 8);
        out[coordinates + 3] = (byte) x;
        out[coordinates + 4] = (byte) (z >>> 24);
        out[coordinates + 5] = (byte) (z >>> 16);
        out[coordinates + 6] = (byte) (z >>> 8);
        out[coordinates + 7] = (byte) z;
        if (!raw) {
            int a = 1, b = 0;
            int end = coordinates + 8;
            for (int i = start; i < end; i++) {
                a += out[i] & 0xFF;
                b += a;
            }
            long sum = (checksum & 65535) + a - 1;
            long weighted = (checksum >>> 16) + b + (long) suffixLength * (a - 1);
            int adler = (int) ((weighted % 65521 << 16) | (sum % 65521));
            int tail = wire.length;
            out[tail] = (byte) (adler >>> 24);
            out[tail + 1] = (byte) (adler >>> 16);
            out[tail + 2] = (byte) (adler >>> 8);
            out[tail + 3] = (byte) adler;
        }
        return out;
    }

    public ByteBuf writeFramed(ByteBuf out, int x, int z) {
        int base = out.writerIndex();
        out.writeBytes(wire);
        return patchAndFinish(out, base, x, z);
    }

    public ByteBuf write(ByteBuf out, int x, int z) {
        int base = out.writerIndex() - prefixLen;
        out.writeBytes(wire, prefixLen, wire.length - prefixLen);
        return patchAndFinish(out, base, x, z);
    }

    private ByteBuf patchAndFinish(ByteBuf out, int base, int x, int z) {
        out.setInt(base + coordinates, x).setInt(base + coordinates + 4, z);
        if (raw) return out;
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
