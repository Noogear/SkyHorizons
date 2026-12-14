package dev.skyhorizons;

import io.netty.channel.Channel;
import io.papermc.paper.connection.PaperCommonConnection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

final class PacketAccess {
    private static final Class<ClientboundLevelChunkWithLightPacket> CHUNK = ClientboundLevelChunkWithLightPacket.class;
    private static final MethodHandle X = getter("x", "getX"), Z = getter("z", "getZ");
    private static final boolean MODERN = CHUNK.isRecord();

    private static MethodHandle getter(String current, String legacy) {
        try {
            return MethodHandles.publicLookup().unreflect(CHUNK.getMethod(CHUNK.isRecord() ? current : legacy));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    static long key(ClientboundLevelChunkWithLightPacket packet) {
        try {
            return HorizonPacer.key((int) X.invokeExact(packet), (int) Z.invokeExact(packet));
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    static Channel channel(PaperCommonConnection<?> connection) throws ReflectiveOperationException {
        var field = PaperCommonConnection.class.getDeclaredField("packetListener");
        field.setAccessible(true);
        return ((ServerCommonPacketListenerImpl) field.get(connection)).connection.channel;
    }

    static ClientboundLoginPacket radius(ClientboundLoginPacket login, int radius) throws ReflectiveOperationException {
        RecordComponent[] fields = ClientboundLoginPacket.class.getRecordComponents();
        Object[] values = new Object[fields.length];
        for (int i = 0; i < fields.length; i++)
            values[i] = fields[i].getName().equals("chunkRadius") ? radius : fields[i].getAccessor().invoke(login);
        return ClientboundLoginPacket.class.getConstructor(Arrays.stream(fields).map(RecordComponent::getType)
            .toArray(Class<?>[]::new)).newInstance(values);
    }

    static void light(RegistryFriendlyByteBuf out, BitSet sky, BitSet block, BitSet darkSky, BitSet darkBlock,
                      List<byte[]> skyLayers, List<byte[]> blockLayers) {
        if (ClientboundLightUpdatePacketData.class.isRecord()) {
            ClientboundLightUpdatePacketData.STREAM_CODEC.encode(out,
                new ClientboundLightUpdatePacketData(sky, block, darkSky, darkBlock, skyLayers, blockLayers));
        } else {
            for (BitSet mask : List.of(sky, block, darkSky, darkBlock)) out.writeBitSet(mask);
            for (List<byte[]> layers : List.of(skyLayers, blockLayers)) {
                out.writeVarInt(layers.size());
                for (byte[] layer : layers) out.writeByteArray(layer);
            }
        }
    }

    static ClientboundLevelChunkWithLightPacket move(ClientboundLevelChunkWithLightPacket template,
                                                     int x, int z, RegistryFriendlyByteBuf scratch) {
        if (MODERN) return new ClientboundLevelChunkWithLightPacket(x, z, template.chunkData(), template.lightData());
        ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(scratch, template);
        scratch.setInt(0, x).setInt(4, z);
        var result = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(scratch);
        result.setReady(true);
        return result;
    }

    static boolean modern() { return MODERN; }
}
