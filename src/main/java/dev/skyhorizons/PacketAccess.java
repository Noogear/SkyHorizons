package dev.skyhorizons;

import io.netty.channel.Channel;
import io.papermc.paper.connection.PaperCommonConnection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.BitSet;
import java.util.List;

final class PacketAccess {
    private static final Class<ClientboundLevelChunkWithLightPacket> CHUNK = ClientboundLevelChunkWithLightPacket.class;
    private static final MethodHandle X = getter("x", "getX"), Z = getter("z", "getZ");
    static final boolean MODERN = CHUNK.isRecord();
    private static final boolean MODERN_LIGHT = ClientboundLightUpdatePacketData.class.isRecord();
    private static final VarHandle LISTENER = listener();
    private static final MethodHandle LOGIN = loginConstructor();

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

    private static VarHandle listener() {
        try {
            var type = PaperCommonConnection.class;
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                .findVarHandle(type, "packetListener", ServerCommonPacketListenerImpl.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    static Channel channel(PaperCommonConnection<?> connection) throws ReflectiveOperationException {
        if (LISTENER == null) throw new NoSuchFieldException("PaperCommonConnection.packetListener");
        return ((ServerCommonPacketListenerImpl) LISTENER.get(connection)).connection.channel;
    }

    // Adapt either login record layout to (original packet, new radius) at initialization.
    private static MethodHandle loginConstructor() {
        try {
            var type = ClientboundLoginPacket.class;
            var fields = type.getRecordComponents();
            var lookup = MethodHandles.publicLookup();
            Class<?>[] types = new Class<?>[fields.length];
            MethodHandle[] getters = new MethodHandle[fields.length];
            int[] order = new int[fields.length];
            for (int i = 0; i < fields.length; i++) {
                types[i] = fields[i].getType();
                if (fields[i].getName().equals("chunkRadius")) order[i] = 1;
                else getters[i] = lookup.unreflect(fields[i].getAccessor());
            }
            var ctor = lookup.findConstructor(type, MethodType.methodType(void.class, types));
            return MethodHandles.permuteArguments(MethodHandles.filterArguments(ctor, 0, getters),
                MethodType.methodType(type, type, int.class), order);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    static ClientboundLoginPacket radius(ClientboundLoginPacket login, int radius) throws ReflectiveOperationException {
        if (LOGIN == null) throw new NoSuchMethodException("Login packet constructor");
        try {
            return (ClientboundLoginPacket) LOGIN.invokeExact(login, radius);
        } catch (Throwable e) {
            throw new ReflectiveOperationException(e);
        }
    }

    static void light(RegistryFriendlyByteBuf out, BitSet sky, BitSet block, BitSet darkSky, BitSet darkBlock,
                      List<byte[]> skyLayers, List<byte[]> blockLayers) {
        if (MODERN_LIGHT) {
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

    static ClientboundLevelChunkWithLightPacket move(ClientboundLevelChunkWithLightPacket template, int x, int z) {
        return new ClientboundLevelChunkWithLightPacket(x, z, template.chunkData(), template.lightData());
    }
}
