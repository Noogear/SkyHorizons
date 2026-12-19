package dev.skyhorizons.codec;

import dev.skyhorizons.nms.NmsTransport;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;

import java.nio.ByteBuffer;

/**
 * Slim immutable encoded chunk frame with precomputed {@code framedLength} and {@code wireBodyLength}
 * for zero-branch size lookups on the Netty EventLoop send path.
 */
public record ChunkFrame(
    ClientboundLevelChunkWithLightPacket packet,
    PatchableTemplate template,
    int bytes,
    int threshold,
    int idLength,
    byte[] wire,
    ByteBuffer directWire,
    int wireOffset,
    int framedLength,
    int wireBodyLength,
    long fingerprint,
    boolean exact
) {
    public static final long AIR = 0L;
    public static final long NATIVE = 1L;
    public static final long SYNTHETIC = 3L;
    public static final long SYNTHETIC_TEMPLATE = 4L;

    public ChunkFrame(
        ClientboundLevelChunkWithLightPacket packet,
        int bytes,
        int threshold,
        int idLength,
        byte[] wire,
        long fingerprint,
        boolean exact
    ) {
        this(
            packet, null, bytes, threshold, idLength, wire, null,
            wire == null ? 0 : WireCompressor.varIntPrefixLength(wire),
            wire == null ? 0 : wire.length,
            wire == null ? 0 : wire.length - WireCompressor.varIntPrefixLength(wire),
            fingerprint, exact
        );
    }

    public static ChunkFrame ofDirect(
        int bytes,
        int threshold,
        int idLength,
        ByteBuffer directWire,
        long fingerprint,
        boolean exact
    ) {
        int len = directWire == null ? 0 : directWire.limit();
        int off = directWire == null ? 0 : WireCompressor.varIntPrefixLength(directWire);
        return new ChunkFrame(null, null, bytes, threshold, idLength, null, directWire, off, len, len - off, fingerprint, exact);
    }

    public static ChunkFrame ofTemplate(
        ClientboundLevelChunkWithLightPacket packet,
        PatchableTemplate template,
        int threshold,
        long fingerprint,
        boolean exact
    ) {
        return new ChunkFrame(
            packet, template, template.uncompressedBytes(), threshold, template.idLength(),
            null, null, 0, template.framedBytes(), template.bytes(), fingerprint, exact
        );
    }

    public boolean isSynthetic() {
        return fingerprint == SYNTHETIC || fingerprint == SYNTHETIC_TEMPLATE;
    }

    public boolean isTemplate() {
        return template != null || fingerprint == AIR || fingerprint == SYNTHETIC_TEMPLATE;
    }

    public boolean hasDirectWire() {
        return directWire != null;
    }

    public int weight() {
        return (packet == null ? 0 : bytes) + framedLength + 256;
    }

    /** Zero-copy Netty view over preframed off-heap wire bytes (caller guarantees {@code directWire != null} and unencrypted). */
    public ByteBuf wrapZeroCopyPreframed() {
        return Unpooled.wrappedBuffer(directWire.duplicate());
    }

    /** Zero-copy Netty view over unframed off-heap wire body (caller guarantees {@code directWire != null} and unencrypted). */
    public ByteBuf wrapZeroCopyUnframed() {
        return Unpooled.wrappedBuffer(directWire.slice(wireOffset, wireBodyLength));
    }

    /** Zero-copy Netty view over the immutable off-heap wire buffer (only safe on unencrypted channels). */
    public ByteBuf wrapZeroCopy(boolean preframed) {
        return preframed ? wrapZeroCopyPreframed() : wrapZeroCopyUnframed();
    }

    /** Appends this frame's preframed bytes (including coordinate-patched templates) directly into {@code dst}. */
    public void writePreframed(ByteBuf dst, int cx, int cz) {
        if (wire != null) dst.writeBytes(wire);
        else if (directWire != null) dst.writeBytes(directWire.duplicate());
        else template.writeFramed(dst, cx, cz);
    }

    /** Appends this frame's unframed wire body (including coordinate-patched templates) directly into {@code dst}. */
    public void writeUnframed(ByteBuf dst, int cx, int cz) {
        if (wire != null) dst.writeBytes(wire, wireOffset, wireBodyLength);
        else if (directWire != null) dst.writeBytes(directWire.slice(wireOffset, wireBodyLength));
        else template.write(dst, cx, cz);
    }

    /** Appends this frame's wire bytes into a destination buffer (used for encrypted coalescing & tests). */
    public void writeTo(ByteBuf dst, boolean preframed) {
        if (preframed) writePreframed(dst, 0, 0);
        else writeUnframed(dst, 0, 0);
    }

    public ClientboundLevelChunkWithLightPacket resolvePacket(RegistryAccess registryAccess, int x, int z) {
        if (packet != null) {
            return template != null ? NmsTransport.moveChunkPacket(packet, x, z) : packet;
        }
        byte[] framed;
        int offset;
        if (template != null) {
            framed = template.materializeFramed(x, z);
            offset = WireCompressor.varIntPrefixLength(framed);
        } else if (wire != null) {
            framed = wire;
            offset = wireOffset;
        } else if (directWire != null) {
            framed = new byte[framedLength];
            directWire.duplicate().get(framed);
            offset = wireOffset;
        } else {
            throw new IllegalStateException("Cannot resolve chunk frame without wire payload");
        }
        byte[] payload = WireCompressor.decodeWirePayload(framed, offset, threshold, idLength);
        var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(payload), registryAccess);
        try {
            var decoded = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            decoded.setReady(true);
            return decoded;
        } finally {
            buf.release();
        }
    }
}
