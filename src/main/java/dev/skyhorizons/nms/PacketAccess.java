package dev.skyhorizons.nms;

import io.netty.channel.Channel;
import io.papermc.paper.connection.PaperCommonConnection;
import net.minecraft.core.SectionPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.BitSet;
import java.util.List;

public final class PacketAccess {
    public static final boolean MODERN = ClientboundLevelChunkWithLightPacket.class.isRecord();
    private static final boolean MODERN_LIGHT = ClientboundLightUpdatePacketData.class.isRecord();
    private static final VarHandle LISTENER = listener();
    private static final VarHandle SECTION_POS = sectionPosHandle();
    private static final VarHandle SECTION_POSITIONS = sectionPositionsHandle();
    private static final VarHandle SECTION_STATES = sectionStatesHandle();
    private static final MethodHandle CHUNK_X = chunkCoordGetter("x", "getX");
    private static final MethodHandle CHUNK_Z = chunkCoordGetter("z", "getZ");
    private static final MethodHandle LOGIN = loginConstructor();
    private static final MethodHandle VEHICLE_POS = vehiclePositionHandle();

    private static MethodHandle chunkCoordGetter(String modernName, String legacyName) {
        var lookup = MethodHandles.publicLookup();
        var type = MethodType.methodType(int.class);
        for (String name : new String[]{modernName, legacyName}) {
            try {
                return lookup.findVirtual(ClientboundLevelChunkWithLightPacket.class, name, type);
            } catch (NoSuchMethodException | IllegalAccessException ignored) {}
        }
        throw new IllegalStateException("Cannot resolve ClientboundLevelChunkWithLightPacket." + modernName);
    }

    public static long key(ClientboundLevelChunkWithLightPacket packet) {
        try {
            int x = (int) CHUNK_X.invokeExact(packet);
            int z = (int) CHUNK_Z.invokeExact(packet);
            return (x & 0xffffffffL) | ((long) z << 32);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot read chunk coordinates", t);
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

    private static VarHandle sectionPosHandle() {
        try {
            var type = ClientboundSectionBlocksUpdatePacket.class;
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                .findVarHandle(type, "sectionPos", SectionPos.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static VarHandle sectionPositionsHandle() {
        try {
            var type = ClientboundSectionBlocksUpdatePacket.class;
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                .findVarHandle(type, "positions", short[].class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static VarHandle sectionStatesHandle() {
        try {
            var type = ClientboundSectionBlocksUpdatePacket.class;
            return MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                .findVarHandle(type, "states", BlockState[].class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    public static SectionPos sectionPos(ClientboundSectionBlocksUpdatePacket packet) {
        return SECTION_POS == null ? null : (SectionPos) SECTION_POS.get(packet);
    }

    public static short[] sectionPositions(ClientboundSectionBlocksUpdatePacket packet) {
        return SECTION_POSITIONS == null ? null : (short[]) SECTION_POSITIONS.get(packet);
    }

    public static BlockState[] sectionStates(ClientboundSectionBlocksUpdatePacket packet) {
        return SECTION_STATES == null ? null : (BlockState[]) SECTION_STATES.get(packet);
    }

    public static Channel channel(PaperCommonConnection<?> connection) throws ReflectiveOperationException {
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

    public static ClientboundLoginPacket radius(ClientboundLoginPacket login, int radius) throws ReflectiveOperationException {
        if (LOGIN == null) throw new NoSuchMethodException("Login packet constructor");
        try {
            return (ClientboundLoginPacket) LOGIN.invokeExact(login, radius);
        } catch (Throwable e) {
            throw new ReflectiveOperationException(e);
        }
    }

    public static void light(RegistryFriendlyByteBuf out, BitSet sky, BitSet block, BitSet darkSky, BitSet darkBlock,
                      List<byte[]> skyLayers, List<byte[]> blockLayers) {
        if (MODERN_LIGHT) {
            ClientboundLightUpdatePacketData.STREAM_CODEC.encode(out,
                new ClientboundLightUpdatePacketData(sky, block, darkSky, darkBlock, skyLayers, blockLayers));
        } else {
            out.writeBitSet(sky);
            out.writeBitSet(block);
            out.writeBitSet(darkSky);
            out.writeBitSet(darkBlock);
            out.writeVarInt(skyLayers.size());
            for (byte[] layer : skyLayers) out.writeByteArray(layer);
            out.writeVarInt(blockLayers.size());
            for (byte[] layer : blockLayers) out.writeByteArray(layer);
        }
    }


    // Cross-version ServerboundMoveVehiclePacket position extractor: 26.1-26.3 position() vs 26.4 movingTo().position().
    private static MethodHandle vehiclePositionHandle() {
        var lookup = MethodHandles.publicLookup();
        try {
            return lookup.findVirtual(ServerboundMoveVehiclePacket.class, "position", MethodType.methodType(Vec3.class));
        } catch (NoSuchMethodException | IllegalAccessException ignored) {}
        try {
            var movingTo = lookup.findVirtual(ServerboundMoveVehiclePacket.class, "movingTo",
                MethodType.methodType(Class.forName("net.minecraft.core.PositionAndRotation")));
            var pos = lookup.findVirtual(movingTo.type().returnType(), "position", MethodType.methodType(Vec3.class));
            return MethodHandles.filterReturnValue(movingTo, pos);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    public static Vec3 vehiclePosition(ServerboundMoveVehiclePacket packet) {
        if (VEHICLE_POS == null) return null;
        try {
            return (Vec3) VEHICLE_POS.invokeExact(packet);
        } catch (Throwable t) {
            return null;
        }
    }

    public static ClientboundLevelChunkWithLightPacket move(ClientboundLevelChunkWithLightPacket template, int x, int z) {
        return new ClientboundLevelChunkWithLightPacket(x, z, template.chunkData(), template.lightData());
    }
}
