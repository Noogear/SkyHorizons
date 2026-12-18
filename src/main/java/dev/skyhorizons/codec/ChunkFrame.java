package dev.skyhorizons.codec;

import dev.skyhorizons.nms.NmsTransport;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;

/**
 * Slim immutable encoded chunk frame record.
 * Wire compression and patchable templates are cleanly delegated to {@link WireCompressor} and {@link PatchableTemplate}.
 */
public record ChunkFrame(
    ClientboundLevelChunkWithLightPacket packet,
    PatchableTemplate template,
    int bytes,
    int threshold,
    int idLength,
    byte[] wire,
    int wireOffset,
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
        this(packet, null, bytes, threshold, idLength, wire,
            wire == null ? 0 : WireCompressor.varIntPrefixLength(wire), fingerprint, exact);
    }

    public static ChunkFrame ofTemplate(
        ClientboundLevelChunkWithLightPacket packet,
        PatchableTemplate template,
        int threshold,
        long fingerprint,
        boolean exact
    ) {
        return new ChunkFrame(packet, template, template.uncompressedBytes(), threshold,
            template.idLength(), null, 0, fingerprint, exact);
    }

    public boolean isSynthetic() {
        return fingerprint == SYNTHETIC || fingerprint == SYNTHETIC_TEMPLATE;
    }

    public boolean isTemplate() {
        return template != null || fingerprint == AIR || fingerprint == SYNTHETIC_TEMPLATE;
    }

    public int weight() {
        return (packet == null ? 0 : bytes)
            + (wire == null ? 0 : wire.length)
            + (template == null ? 0 : template.framedBytes())
            + 256;
    }

    public int wireBodyLength() {
        return wire.length - wireOffset;
    }

    public ClientboundLevelChunkWithLightPacket resolvePacket(RegistryAccess registryAccess, int x, int z) {
        if (packet != null) {
            return template != null ? NmsTransport.moveChunkPacket(packet, x, z) : packet;
        }
        byte[] framed = template != null ? template.materializeFramed(x, z) : wire;
        int offset = template != null ? WireCompressor.varIntPrefixLength(framed) : wireOffset;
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
