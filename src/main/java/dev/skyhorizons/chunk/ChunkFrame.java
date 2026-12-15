package dev.skyhorizons.chunk;

import com.velocitypowered.natives.compression.VelocityCompressor;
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
import java.util.zip.CRC32;
import java.util.zip.CRC32C;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

public record ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, int idLength, byte[] wire,
                  long fingerprint, boolean exact) {
    public static final long AIR = 0, NATIVE = 1;

    private static final ConcurrentLinkedQueue<VelocityCompressor> ALLOCATED_COMPRESSORS = new ConcurrentLinkedQueue<>();

    private static final class ThreadEncoders {
        final CRC32 crc32 = new CRC32();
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

    ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, byte[] wire,
               long fingerprint, boolean exact) {
        this(packet, bytes, threshold, 0, wire, fingerprint, exact);
    }

    static long fingerprint(ByteBuf data) {
        ThreadEncoders enc = ENCODERS.get();
        enc.crc32.reset();
        enc.crc32c.reset();
        var nio = data.nioBuffer();
        enc.crc32.update(nio);
        nio.rewind();
        enc.crc32c.update(nio);
        long hash = enc.crc32.getValue() << 32 | enc.crc32c.getValue();
        return hash == AIR || hash == NATIVE || hash == Long.MIN_VALUE ? 2L : hash;
    }

    public int weight() {
        return (packet == null ? 0 : bytes) + (wire == null ? 0 : wire.length) + 256;
    }

    public ClientboundLevelChunkWithLightPacket resolvePacket(RegistryAccess registryAccess) {
        if (packet != null) return packet;
        byte[] payload = decodeWirePayload(wire, threshold, idLength);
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
        if (wire == null || idLength < 0)
            throw new IllegalStateException("Cannot decode chunk frame without wire payload");
        if (threshold < 0) {
            if (idLength >= wire.length)
                throw new IllegalStateException("Invalid raw chunk frame wire length");
            byte[] payload = new byte[wire.length - idLength];
            System.arraycopy(wire, idLength, payload, 0, payload.length);
            return payload;
        }
        ByteBuf in = Unpooled.wrappedBuffer(wire);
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
                inflater.setInput(wire, in.readerIndex(), in.readableBytes());
                int offset = 0;
                while (offset < dataLength && !inflater.finished()) {
                    int n = inflater.inflate(inflated, offset, dataLength - offset);
                    if (n == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break;
                    }
                    offset += n;
                }
                if (offset != dataLength)
                    throw new IllegalStateException("Truncated compressed chunk frame: " + offset + "/" + dataLength);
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

    static byte[] encodeWire(ByteBuf data, int threshold) {
        return encodeWire(data, threshold, Deflater.DEFAULT_COMPRESSION);
    }

    static byte[] encodeWire(ByteBuf data, int threshold, int level) {
        int size = data.readableBytes();
        if (threshold < 0) {
            byte[] raw = new byte[size];
            data.getBytes(data.readerIndex(), raw);
            return raw;
        }
        if (size < threshold) {
            byte[] result = new byte[size + 1];
            result[0] = 0; // VarInt(0) = uncompressed marker
            data.getBytes(data.readerIndex(), result, 1, size);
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
                byte[] result = new byte[dst.readableBytes()];
                dst.readBytes(result);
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
            byte[] result = new byte[dst.readableBytes()];
            dst.readBytes(result);
            return result;
        } finally {
            dst.release();
        }
    }

    public static final class EmptyTemplate {
        private final byte[] wire;
        private final int coordinates, suffixLength, start;
        private final long checksum;
        private final boolean raw;

        public static EmptyTemplate raw(ByteBuf data, int idLength) {
            byte[] rawBytes = new byte[data.readableBytes()];
            data.getBytes(data.readerIndex(), rawBytes);
            return new EmptyTemplate(rawBytes, idLength);
        }

        public static EmptyTemplate uncompressed(ByteBuf data, int idLength) {
            int len = data.readableBytes();
            byte[] frame = new byte[len + 1];
            frame[0] = 0; // VarInt(0) uncompressed marker for threshold >= 0
            data.getBytes(data.readerIndex(), frame, 1, len);
            return new EmptyTemplate(frame, idLength + 1);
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

        public boolean isRaw() { return raw; }

        public int bytes() { return raw ? wire.length : wire.length + 4; }

        public ByteBuf write(ByteBuf out, int x, int z) {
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
}
