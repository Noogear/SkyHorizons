package dev.skyhorizons.codec;

import com.velocitypowered.natives.compression.VelocityCompressor;
import com.velocitypowered.natives.util.BufferPreference;
import com.velocitypowered.natives.util.MoreByteBufUtils;
import com.velocitypowered.natives.util.Natives;
import dev.skyhorizons.core.ScratchPool;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import net.minecraft.network.VarInt;

import java.util.zip.CRC32C;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Unified wire framing, Velocity/JDK Zlib compression, decompression, and hardware CRC32C fingerprinting.
 */
public final class WireCompressor {
    private static final long FINGERPRINT_LEN_MIX = 0x9E3779B9L;

    private static final class ThreadEncoders {
        final CRC32C crc32c = new CRC32C();
        final byte[] deflateScratch = new byte[8192];
        int velocityLevel = Integer.MIN_VALUE, deflaterLevel = Integer.MIN_VALUE;
        VelocityCompressor velocity;
        boolean velocityDisabled;
        Deflater deflater;

        VelocityCompressor velocityFor(int level) {
            if (velocityDisabled) return null;
            if (velocity != null && velocityLevel == level) return velocity;
            closeVelocity();
            try {
                velocity = Natives.compress.get().create(level);
                velocityLevel = level;
                return velocity;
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

        void closeVelocity() {
            if (velocity != null) { try { velocity.close(); } catch (RuntimeException ignored) {} velocity = null; }
        }

        void closeAll() {
            closeVelocity();
            if (deflater != null) { try { deflater.end(); } catch (RuntimeException ignored) {} deflater = null; }
        }
    }

    private static final ScratchPool<ThreadEncoders> POOL = ScratchPool.of(ThreadEncoders::new, ThreadEncoders::closeAll);

    private WireCompressor() {}
    public static void closeAll() { POOL.closePool(); }

    public static int writeVarInt(byte[] dest, int value) {
        int i = 0;
        while ((value & ~0x7F) != 0) { dest[i++] = (byte) ((value & 0x7F) | 0x80); value >>>= 7; }
        dest[i++] = (byte) value;
        return i;
    }

    public static byte[] prependLength(byte[] body, int bodyLength) {
        int prefixLen = VarInt.getByteSize(bodyLength);
        byte[] framed = new byte[prefixLen + body.length];
        writeVarInt(framed, bodyLength);
        System.arraycopy(body, 0, framed, prefixLen, body.length);
        return framed;
    }

    public static int varIntPrefixLength(byte[] framed) {
        int i = 0;
        while (i < framed.length && (framed[i] & 0x80) != 0) i++;
        return i < framed.length ? i + 1 : 0;
    }

    private static byte[] frameBuffer(ByteBuf dst) {
        int bodyLen = dst.readableBytes();
        int prefixLen = VarInt.getByteSize(bodyLen);
        byte[] result = new byte[prefixLen + bodyLen];
        writeVarInt(result, bodyLen);
        dst.readBytes(result, prefixLen, bodyLen);
        return result;
    }

    public static long fingerprint(ByteBuf data) {
        CRC32C crc32c = POOL.get().crc32c;
        var nio = data.nioBuffer();
        int len = nio.remaining(), pos = nio.position(), lim = nio.limit(), mid = len >>> 1;
        crc32c.reset();
        nio.limit(pos + mid);
        crc32c.update(nio);
        long hi = crc32c.getValue();
        crc32c.reset();
        nio.limit(lim);
        nio.position(pos + mid);
        crc32c.update(nio);
        long hash = (hi << 32) | ((crc32c.getValue() ^ (len * FINGERPRINT_LEN_MIX)) & 0xFFFFFFFFL);
        return hash == ChunkFrame.AIR || hash == ChunkFrame.NATIVE || hash == ChunkFrame.SYNTHETIC || hash == ChunkFrame.SYNTHETIC_TEMPLATE || hash == Long.MIN_VALUE ? 2L : hash;
    }

    public static ByteBuf allocateEncodeBuffer(int initialCapacity, int maxCapacity, int threshold, int level) {
        var alloc = PooledByteBufAllocator.DEFAULT;
        if (threshold >= 0) {
            VelocityCompressor comp = POOL.get().velocityFor(level);
            if (comp != null && (comp.preferredBufferType() == BufferPreference.DIRECT_REQUIRED
                || comp.preferredBufferType() == BufferPreference.DIRECT_PREFERRED)) {
                return alloc.directBuffer(initialCapacity, maxCapacity);
            }
        }
        return alloc.heapBuffer(initialCapacity, maxCapacity);
    }

    public static byte[] encodeWire(ByteBuf data, int threshold) {
        return encodeWire(data, threshold, Deflater.DEFAULT_COMPRESSION);
    }

    public static byte[] encodeWire(ByteBuf data, int threshold, int level) {
        int size = data.readableBytes();
        if (threshold < 0) {
            int prefixLen = VarInt.getByteSize(size);
            byte[] raw = new byte[prefixLen + size];
            writeVarInt(raw, size);
            data.getBytes(data.readerIndex(), raw, prefixLen, size);
            return raw;
        }
        if (size < threshold) {
            int bodyLen = size + 1, prefixLen = VarInt.getByteSize(bodyLen);
            byte[] result = new byte[prefixLen + bodyLen];
            writeVarInt(result, bodyLen);
            result[prefixLen] = 0;
            data.getBytes(data.readerIndex(), result, prefixLen + 1, size);
            return result;
        }

        ThreadEncoders enc = POOL.get();
        VelocityCompressor nativeComp = enc.velocityFor(level);
        if (nativeComp != null) {
            var alloc = PooledByteBufAllocator.DEFAULT;
            ByteBuf src = null, dst = null;
            try {
                src = MoreByteBufUtils.ensureCompatible(alloc, nativeComp, data.slice());
                dst = MoreByteBufUtils.preferredBuffer(alloc, nativeComp, size + 16);
                VarInt.write(dst, size);
                nativeComp.deflate(src, dst);
                return frameBuffer(dst);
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
            return frameBuffer(dst);
        } finally {
            dst.release();
        }
    }

    public static byte[] decodeWirePayload(byte[] wire, int offset, int threshold, int idLength) {
        if (wire == null || offset < 0 || offset > wire.length || idLength < 0)
            throw new IllegalStateException("Cannot decode chunk frame without wire payload");
        int bodyLen = wire.length - offset;
        if (threshold < 0) {
            if (idLength >= bodyLen) throw new IllegalStateException("Invalid raw chunk frame wire length");
            byte[] payload = new byte[bodyLen - idLength];
            System.arraycopy(wire, offset + idLength, payload, 0, payload.length);
            return payload;
        }
        ByteBuf in = Unpooled.wrappedBuffer(wire, offset, bodyLen);
        try {
            int dataLength = VarInt.read(in);
            if (dataLength == 0) {
                if (in.readableBytes() <= idLength) throw new IllegalStateException("Invalid uncompressed chunk frame wire length");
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
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break;
                    pos += n;
                }
                if (pos != dataLength) throw new IllegalStateException("Truncated compressed chunk frame: " + pos + "/" + dataLength);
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
}
