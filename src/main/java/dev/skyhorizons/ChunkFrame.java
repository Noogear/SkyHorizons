package dev.skyhorizons;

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
import java.util.zip.CRC32;
import java.util.zip.CRC32C;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;

record ChunkFrame(ClientboundLevelChunkWithLightPacket packet, int bytes, int threshold, int idLength, byte[] wire,
                  long fingerprint, boolean exact) {
    static final long AIR = 0, NATIVE = 1;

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

    static void closeCompressors() {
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

    int weight() {
        return (packet == null ? 0 : bytes) + (wire == null ? 0 : wire.length) + 256;
    }

    ClientboundLevelChunkWithLightPacket resolvePacket(RegistryAccess registryAccess) {
        if (packet != null) return packet;
        if (wire == null || idLength < 0 || idLength >= wire.length)
            throw new IllegalStateException("Cannot decode raw chunk frame without wire payload");
        var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(wire, idLength, wire.length - idLength), registryAccess);
        try {
            var decoded = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            decoded.setReady(true);
            return decoded;
        } finally {
            buf.release();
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
}
