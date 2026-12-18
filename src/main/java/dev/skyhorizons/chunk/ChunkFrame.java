package dev.skyhorizons.chunk;

import com.velocitypowered.natives.compression.VelocityCompressor;
import com.velocitypowered.natives.util.BufferPreference;
import com.velocitypowered.natives.util.MoreByteBufUtils;
import com.velocitypowered.natives.util.Natives;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.zip.Adler32;
import java.util.zip.CRC32C;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

public record ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, int idLength,
                  byte[] wire, int wireOffset, long fingerprint, boolean exact) {
    public static final long AIR = 0, NATIVE = 1, SYNTHETIC = 3;
    private static final long FINGERPRINT_LEN_MIX = 0x9E3779B9L;

    private static final ConcurrentLinkedQueue<VelocityCompressor> ALLOCATED_COMPRESSORS = new ConcurrentLinkedQueue<>();

    private static final class ThreadEncoders {
        final CRC32C crc32c = new CRC32C();
        final byte[] deflateScratch = new byte[8192];
        int velocityLevel = Integer.MIN_VALUE;
        VelocityCompressor velocity;
        boolean velocityDisabled;
        int deflaterLevel = Integer.MIN_VALUE;
        Deflater deflater;

        VelocityCompressor velocityFor(int level) {
            if (velocityDisabled) return null;
            if (velocity != null && velocityLevel == level) return velocity;
            if (velocity != null) {
                try { velocity.close(); } catch (RuntimeException ignored) {}
                velocity = null;
            }
            try {
                VelocityCompressor created = Natives.compress.get().create(level);
                ALLOCATED_COMPRESSORS.add(created);
                velocity = created;
                velocityLevel = level;
                return created;
            } catch (Throwable t) {
                velocityDisabled = true;
                return null;
            }
        }

        Deflater deflaterFor(int level) {
            if (deflater == null || deflaterLevel != level) {
                if (deflater != null) deflater.end();
                deflater = new Deflater(level);
                deflaterLevel = level;
            } else {
                deflater.reset();
            }
            return deflater;
        }
    }

    private static final ThreadLocal<ThreadEncoders> ENCODERS = ThreadLocal.withInitial(ThreadEncoders::new);

    public static void closeCompressors() {
        VelocityCompressor compressor;
        while ((compressor = ALLOCATED_COMPRESSORS.poll()) != null) {
            try { compressor.close(); } catch (RuntimeException ignored) {}
        }
    }

    public ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, int idLength, byte[] wire,
               long fingerprint, boolean exact) {
        this(packet, bytes, threshold, idLength, wire, wire == null ? 0 : varIntPrefixLength(wire), fingerprint, exact);
    }

    ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, byte[] wire,
               long fingerprint, boolean exact) {
        this(packet, bytes, threshold, 0, wire, wire == null ? 0 : varIntPrefixLength(wire), fingerprint, exact);
    }

    static int writeVarInt(byte[] dest, int value) {
        int i = 0;
        while ((value & ~0x7F) != 0) {
            dest[i++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        dest[i++] = (byte) value;
        return i;
    }

    static byte[] prependLength(byte[] body, int bodyLength) {
        int prefixLen = VarInt.getByteSize(bodyLength);
        byte[] framed = new byte[prefixLen + body.length];
        writeVarInt(framed, bodyLength);
        System.arraycopy(body, 0, framed, prefixLen, body.length);
        return framed;
    }

    private static int varIntPrefixLength(byte[] framed) {
        int i = 0;
        while (i < framed.length && (framed[i] & 0x80) != 0) i++;
        return i < framed.length ? i + 1 : 0;
    }

    // Single-pass split-lane hardware CRC32C: halves memory bandwidth vs CRC32+CRC32C while preserving 64-bit collision resistance.
    static long fingerprint(ByteBuf data) {
        CRC32C crc32c = ENCODERS.get().crc32c;
        var nio = data.nioBuffer();
        int len = nio.remaining();
        int pos = nio.position();
        int lim = nio.limit();
        int mid = len >>> 1;

        crc32c.reset();
        nio.limit(pos + mid);
        crc32c.update(nio);
        long hi = crc32c.getValue();

        crc32c.reset();
        nio.limit(lim);
        nio.position(pos + mid);
        crc32c.update(nio);
        long lo = (crc32c.getValue() ^ (len * FINGERPRINT_LEN_MIX)) & 0xFFFFFFFFL;

        long hash = (hi << 32) | lo;
        return hash == AIR || hash == NATIVE || hash == SYNTHETIC || hash == Long.MIN_VALUE ? 2L : hash;
    }

    public int weight() {
        return (packet == null ? 0 : bytes) + (wire == null ? 0 : wire.length) + 256;
    }

    public int wireBodyLength() {
        return wire.length - wireOffset;
    }

    public ClientboundLevelChunkWithLightPacket resolvePacket(RegistryAccess registryAccess) {
        if (packet != null) return packet;
        byte[] payload = decodeWirePayload(wire, wireOffset, threshold, idLength);
        var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(payload), registryAccess);
        try {
            var decoded = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            decoded.setReady(true);
            return decoded;
        } finally {
            buf.release();
        }
    }

    static byte[] decodeWirePayload(byte[] wire, int threshold, int idLength) {
        return decodeWirePayload(wire, 0, threshold, idLength);
    }

    static byte[] decodeWirePayload(byte[] wire, int offset, int threshold, int idLength) {
        if (wire == null || offset < 0 || offset > wire.length || idLength < 0)
            throw new IllegalStateException("Cannot decode chunk frame without wire payload");
        int bodyLen = wire.length - offset;
        if (threshold < 0) {
            if (idLength >= bodyLen)
                throw new IllegalStateException("Invalid raw chunk frame wire length");
            byte[] payload = new byte[bodyLen - idLength];
            System.arraycopy(wire, offset + idLength, payload, 0, payload.length);
            return payload;
        }
        ByteBuf in = Unpooled.wrappedBuffer(wire, offset, bodyLen);
        try {
            int dataLength = VarInt.read(in);
            if (dataLength == 0) {
                if (in.readableBytes() <= idLength)
                    throw new IllegalStateException("Invalid uncompressed chunk frame wire length");
                in.skipBytes(idLength);
                byte[] payload = new byte[in.readableBytes()];
                in.readBytes(payload);
                return payload;
            }
            if (dataLength <= idLength || dataLength > 8 * 1024 * 1024)
                throw new IllegalStateException("Invalid compressed chunk frame size: " + dataLength);
            byte[] inflated = new byte[dataLength];
            Inflater inflater = new Inflater();
            try {
                inflater.setInput(wire, offset + in.readerIndex(), in.readableBytes());
                int pos = 0;
                while (pos < dataLength && !inflater.finished()) {
                    int n = inflater.inflate(inflated, pos, dataLength - pos);
                    if (n == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break;
                    }
                    pos += n;
                }
                if (pos != dataLength)
                    throw new IllegalStateException("Truncated compressed chunk frame: " + pos + "/" + dataLength);
            } catch (DataFormatException e) {
                throw new IllegalStateException("Corrupted compressed chunk frame", e);
            } finally {
                inflater.end();
            }
            byte[] payload = new byte[dataLength - idLength];
            System.arraycopy(inflated, idLength, payload, 0, payload.length);
            return payload;
        } finally {
            in.release();
        }
    }

    // Allocates a ByteBuf matching the active compressor's preferred buffer type (Direct for native libdeflate),
    // eliminating the 30-60 KiB heap->direct copy in MoreByteBufUtils.ensureCompatible on every cold chunk encode.
    static ByteBuf allocateEncodeBuffer(int initialCapacity, int maxCapacity, int threshold, int level) {
        var alloc = PooledByteBufAllocator.DEFAULT;
        if (threshold >= 0) {
            VelocityCompressor nativeComp = ENCODERS.get().velocityFor(level);
            if (nativeComp != null) {
                BufferPreference pref = nativeComp.preferredBufferType();
                if (pref == BufferPreference.DIRECT_REQUIRED || pref == BufferPreference.DIRECT_PREFERRED) {
                    return alloc.directBuffer(initialCapacity, maxCapacity);
                }
            }
        }
        return alloc.heapBuffer(initialCapacity, maxCapacity);
    }

    static byte[] encodeWire(ByteBuf data, int threshold) {
        return encodeWire(data, threshold, Deflater.DEFAULT_COMPRESSION);
    }

    // Encodes length-prefixed wire frame: [VarInt(bodyLen)][body] in a single allocation.
    static byte[] encodeWire(ByteBuf data, int threshold, int level) {
        int size = data.readableBytes();
        if (threshold < 0) {
            int prefixLen = VarInt.getByteSize(size);
            byte[] raw = new byte[prefixLen + size];
            writeVarInt(raw, size);
            data.getBytes(data.readerIndex(), raw, prefixLen, size);
            return raw;
        }
        if (size < threshold) {
            int bodyLen = size + 1;
            int prefixLen = VarInt.getByteSize(bodyLen);
            byte[] result = new byte[prefixLen + bodyLen];
            writeVarInt(result, bodyLen);
            result[prefixLen] = 0; // VarInt(0) = uncompressed marker
            data.getBytes(data.readerIndex(), result, prefixLen + 1, size);
            return result;
        }

        ThreadEncoders enc = ENCODERS.get();
        VelocityCompressor nativeComp = enc.velocityFor(level);
        if (nativeComp != null) {
            var alloc = PooledByteBufAllocator.DEFAULT;
            ByteBuf src = null;
            ByteBuf dst = null;
            try {
                src = MoreByteBufUtils.ensureCompatible(alloc, nativeComp, data.slice());
                dst = MoreByteBufUtils.preferredBuffer(alloc, nativeComp, size + 16);
                VarInt.write(dst, size);
                nativeComp.deflate(src, dst);
                int bodyLen = dst.readableBytes();
                int prefixLen = VarInt.getByteSize(bodyLen);
                byte[] result = new byte[prefixLen + bodyLen];
                writeVarInt(result, bodyLen);
                dst.readBytes(result, prefixLen, bodyLen);
                return result;
            } catch (DataFormatException | RuntimeException | LinkageError ignored) {
                enc.velocityDisabled = true;
            } finally {
                if (src != null) src.release();
                if (dst != null) dst.release();
            }
        }

        ByteBuf dst = PooledByteBufAllocator.DEFAULT.heapBuffer(size / 2 + 64);
        try {
            VarInt.write(dst, size);
            Deflater zlib = enc.deflaterFor(level);
            zlib.setInput(data.nioBuffer());
            zlib.finish();
            byte[] block = enc.deflateScratch;
            while (!zlib.finished()) {
                int written = zlib.deflate(block);
                if (written > 0) dst.writeBytes(block, 0, written);
            }
            int bodyLen = dst.readableBytes();
            int prefixLen = VarInt.getByteSize(bodyLen);
            byte[] result = new byte[prefixLen + bodyLen];
            writeVarInt(result, bodyLen);
            dst.readBytes(result, prefixLen, bodyLen);
            return result;
        } finally {
            dst.release();
        }
    }

    public static final class EmptyTemplate {
        private final byte[] wire; // preframed: [VarInt(bodyBytes)][body (minus 4-byte adler when compressed)]
        private final int prefixLen, bodyBytes, framedBytes;
        private final int uncompressedBytes, idLength;
        private final int coordinates, suffixLength, start;
        private final long checksum;
        private final boolean raw;

        public static EmptyTemplate raw(ByteBuf data, int idLength) {
            int bodyLen = data.readableBytes();
            int prefixLen = VarInt.getByteSize(bodyLen);
            byte[] framed = new byte[prefixLen + bodyLen];
            writeVarInt(framed, bodyLen);
            data.getBytes(data.readerIndex(), framed, prefixLen, bodyLen);
            return new EmptyTemplate(framed, prefixLen, bodyLen, bodyLen, idLength, prefixLen + idLength);
        }

        public static EmptyTemplate uncompressed(ByteBuf data, int idLength) {
            int len = data.readableBytes();
            int bodyLen = len + 1;
            int prefixLen = VarInt.getByteSize(bodyLen);
            byte[] framed = new byte[prefixLen + bodyLen];
            writeVarInt(framed, bodyLen);
            framed[prefixLen] = 0; // VarInt(0) uncompressed marker for threshold >= 0
            data.getBytes(data.readerIndex(), framed, prefixLen + 1, len);
            return new EmptyTemplate(framed, prefixLen, bodyLen, len, idLength, prefixLen + 1 + idLength);
        }

        private EmptyTemplate(byte[] framedBytesArr, int prefixLen, int bodyBytes, int uncompressedBytes, int idLength, int coordinates) {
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

        EmptyTemplate(ByteBuf data, int idLength) {
            this(data, idLength, Deflater.BEST_COMPRESSION);
        }

        EmptyTemplate(ByteBuf data, int idLength, int compressionLevel) {
            this.raw = false;
            this.uncompressedBytes = data.readableBytes();
            this.idLength = idLength;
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
                writeVarInt(framed, this.bodyBytes);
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

        /**
         * Materializes a standalone length-prefixed wire frame for {@code (x, z)} with zero ByteBuf,
         * Deflater, or CRC32C overhead using RFC 1950 Adler-32 prefix concatenation.
         */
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
}
