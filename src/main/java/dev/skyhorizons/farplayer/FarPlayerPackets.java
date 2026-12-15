package dev.skyhorizons.farplayer;

import com.mojang.datafixers.util.Pair;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

// Cross-version protocol helpers for vanilla-compatible far-player replicas (MC 26.1 / 26.2 / 26.3 / 26.4).
// All version-specific NMS classes (EntityTypes vs EntityType, PositionPath vs PositionMoveRotation,
// VecDelta vs short delta, ServerLevel.getNextEntityId vs Entity.nextEntityId) are resolved once via
// static MethodHandles so a single JAR runs with zero hot-path reflection overhead.
public final class FarPlayerPackets {
    static final EquipmentSlot[] EQUIPMENT_SLOTS = {
        EquipmentSlot.MAINHAND,
        EquipmentSlot.OFFHAND,
        EquipmentSlot.HEAD,
        EquipmentSlot.CHEST,
        EquipmentSlot.LEGS,
        EquipmentSlot.FEET
    };

    private static final AtomicInteger FALLBACK_ENTITY_IDS = new AtomicInteger(1_000_000_000);

    private static final EntityDataAccessor<Byte> DATA_SHARED_FLAGS =
        findAccessor(Entity.class, "DATA_SHARED_FLAGS_ID");
    private static final EntityDataAccessor<Pose> DATA_POSE =
        findAccessor(Entity.class, "DATA_POSE");
    private static final EntityDataAccessor<Byte> DATA_LIVING_FLAGS =
        findAccessor(LivingEntity.class, "DATA_LIVING_ENTITY_FLAGS");
    private static final EntityDataAccessor<HumanoidArm> DATA_MAIN_HAND =
        findAccessor(Avatar.class, "DATA_PLAYER_MAIN_HAND");
    private static final EntityDataAccessor<Byte> DATA_SKIN_PARTS =
        findAccessor(Avatar.class, "DATA_PLAYER_MODE_CUSTOMISATION");

    private static final Class<?> ENTITY_TYPE_CLASS = resolveEntityTypeClass();
    private static final Object PLAYER_ENTITY_TYPE = resolvePlayerEntityType();
    private static final MethodHandle ADD_ENTITY_CTOR = resolveAddEntityCtor();
    private static final MethodHandle ADD_ENTITY_GET_TYPE = resolveAddEntityGetType();
    private static final MethodHandle REMOVE_ENTITY_IDS = resolveRemoveEntityIds();
    private static final MethodHandle NEXT_ENTITY_ID_LEVEL = resolveNextEntityIdLevel();
    private static final MethodHandle NEXT_ENTITY_ID_STATIC = resolveNextEntityIdStatic();
    private static final MethodHandle ATTRIBUTES_SNAPSHOT_CTOR = findAttributesSnapshotCtor();

    // Position sync (26.4 6-arg PositionPath+headYaw / 26.3 5-arg PositionPath / 26.1 PositionMoveRotation)
    private static final MethodHandle POSITION_PATH_OF = resolvePositionPathOf();
    private static final MethodHandle POSITION_SYNC_6_CTOR = resolvePositionSync6Ctor();
    private static final MethodHandle POSITION_SYNC_5_CTOR = resolvePositionSync5Ctor();
    private static final MethodHandle POSITION_MOVE_ROT_CTOR = resolvePositionMoveRotCtor();
    private static final MethodHandle POSITION_SYNC_LEGACY_CTOR = resolvePositionSyncLegacyCtor();
    static final boolean POSITION_SYNC_HAS_HEAD_YAW = POSITION_SYNC_6_CTOR != null;

    // Relative movement (26.3+ VecDelta vs 26.1 short xa/ya/za)
    private static final Class<?> VEC_DELTA_CLASS = findClassOrNull("net.minecraft.network.protocol.game.VecDelta");
    private static final MethodHandle TRY_ENCODE_DELTA = resolveTryEncodeDelta();
    private static final MethodHandle MOVE_POS_DELTA_CTOR = resolveMovePosDeltaCtor();
    private static final MethodHandle MOVE_POS_ROT_DELTA_CTOR = resolveMovePosRotDeltaCtor();
    private static final MethodHandle MOVE_POS_SHORT_CTOR = resolveMovePosShortCtor();
    private static final MethodHandle MOVE_POS_ROT_SHORT_CTOR = resolveMovePosRotShortCtor();
    private static final MethodHandle ROTATE_HEAD_CTOR = resolveRotateHeadCtor();
    private static final ThreadLocal<FriendlyByteBuf> ROTATE_HEAD_BUF =
        ThreadLocal.withInitial(() -> new FriendlyByteBuf(Unpooled.buffer(8)));

    // Cross-version swing packets: 26.4 ClientboundSwingAnimationPacket/ServerboundPunchPacket vs 26.1-26.3 ClientboundAnimatePacket/ServerboundSwingPacket
    private static final Class<?> SERVERBOUND_SWING_CLASS = findClassOrNull("net.minecraft.network.protocol.game.ServerboundSwingPacket");
    private static final MethodHandle SERVERBOUND_SWING_HAND = resolveNoArgHandle(SERVERBOUND_SWING_CLASS, "getHand", InteractionHand.class);
    private static final Class<?> SERVERBOUND_PUNCH_CLASS = findClassOrNull("net.minecraft.network.protocol.game.ServerboundPunchPacket");
    public static final Class<?> INBOUND_SWING_CLASS =
        (SERVERBOUND_SWING_CLASS != null && SERVERBOUND_SWING_HAND != null) ? SERVERBOUND_SWING_CLASS : SERVERBOUND_PUNCH_CLASS;
    private static final boolean INBOUND_SWING_HAS_HAND =
        SERVERBOUND_SWING_CLASS != null && SERVERBOUND_SWING_HAND != null;

    private static final Class<?> CLIENTBOUND_SWING_CLASS = findClassOrNull("net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket");
    private static final MethodHandle CLIENTBOUND_SWING_ID = resolveNoArgHandle(CLIENTBOUND_SWING_CLASS, "entityId", int.class);
    private static final MethodHandle CLIENTBOUND_SWING_HAND = resolveNoArgHandle(CLIENTBOUND_SWING_CLASS, "hand", InteractionHand.class);
    private static final boolean OUTBOUND_USES_SWING_PACKET =
        CLIENTBOUND_SWING_CLASS != null && CLIENTBOUND_SWING_ID != null && CLIENTBOUND_SWING_HAND != null;
    public static final Class<?> OUTBOUND_SWING_CLASS =
        OUTBOUND_USES_SWING_PACKET ? CLIENTBOUND_SWING_CLASS : ClientboundAnimatePacket.class;
    private static final Object DEFAULT_SWING_ANIMATION = resolveDefaultSwingAnimation();
    private static final MethodHandle CLIENTBOUND_SWING_CTOR = resolveClientboundSwingCtor();

    private static MethodHandle resolveNoArgHandle(Class<?> owner, String name, Class<?> ret) {
        if (owner == null) return null;
        try {
            return MethodHandles.publicLookup()
                .findVirtual(owner, name, MethodType.methodType(ret))
                .asType(MethodType.methodType(ret, Object.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static Object resolveDefaultSwingAnimation() {
        Class<?> cls = findClassOrNull("net.minecraft.world.item.component.SwingAnimation");
        if (cls == null) return null;
        try {
            return cls.getField("DEFAULT").get(null);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolveClientboundSwingCtor() {
        if (CLIENTBOUND_SWING_CLASS == null || DEFAULT_SWING_ANIMATION == null) return null;
        try {
            return MethodHandles.publicLookup().findConstructor(
                CLIENTBOUND_SWING_CLASS,
                MethodType.methodType(void.class, int.class, InteractionHand.class, DEFAULT_SWING_ANIMATION.getClass())
            ).asType(MethodType.methodType(Packet.class, int.class, InteractionHand.class, Object.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private FarPlayerPackets() {}

    private static Class<?> findClassOrNull(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> EntityDataAccessor<T> findAccessor(Class<?> owner, String field) {
        try {
            var handle = MethodHandles.privateLookupIn(owner, MethodHandles.lookup())
                .findStaticVarHandle(owner, field, EntityDataAccessor.class);
            return (EntityDataAccessor<T>) handle.get();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static Class<?> resolveEntityTypeClass() {
        Class<?> c = findClassOrNull("net.minecraft.world.entity.EntityType");
        if (c == null) throw new IllegalStateException("Cannot find net.minecraft.world.entity.EntityType");
        return c;
    }

    private static Object resolvePlayerEntityType() {
        // MC 26.3+ moved PLAYER constant to EntityTypes; MC 26.1 has EntityType.PLAYER.
        for (String holderName : new String[]{
            "net.minecraft.world.entity.EntityTypes",
            "net.minecraft.world.entity.EntityType"
        }) {
            Class<?> holder = findClassOrNull(holderName);
            if (holder == null) continue;
            try {
                return MethodHandles.publicLookup().findStaticGetter(holder, "PLAYER", ENTITY_TYPE_CLASS).invoke();
            } catch (Throwable ignored) {}
        }
        throw new IllegalStateException("Cannot resolve PLAYER EntityType constant");
    }

    private static MethodHandle resolveAddEntityCtor() {
        try {
            return MethodHandles.publicLookup().findConstructor(
                ClientboundAddEntityPacket.class,
                MethodType.methodType(void.class, int.class, UUID.class, double.class, double.class, double.class,
                    float.class, float.class, ENTITY_TYPE_CLASS, int.class, Vec3.class, double.class)
            ).asType(MethodType.methodType(ClientboundAddEntityPacket.class, int.class, UUID.class,
                double.class, double.class, double.class, float.class, float.class, Object.class, int.class, Vec3.class, double.class));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot resolve ClientboundAddEntityPacket constructor", e);
        }
    }

    private static MethodHandle resolveAddEntityGetType() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                ClientboundAddEntityPacket.class, "getType", MethodType.methodType(ENTITY_TYPE_CLASS)
            ).asType(MethodType.methodType(Object.class, ClientboundAddEntityPacket.class));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot resolve ClientboundAddEntityPacket.getType", e);
        }
    }

    private static MethodHandle resolveRemoveEntityIds() {
        var lookup = MethodHandles.publicLookup();
        var mt = MethodType.methodType(IntList.class);
        for (String name : new String[]{"entityIds", "getEntityIds"}) {
            try {
                return lookup.findVirtual(ClientboundRemoveEntitiesPacket.class, name, mt);
            } catch (NoSuchMethodException | IllegalAccessException ignored) {}
        }
        throw new IllegalStateException("Cannot resolve ClientboundRemoveEntitiesPacket entityIds accessor");
    }

    private static MethodHandle resolveNextEntityIdLevel() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                ServerLevel.class, "getNextEntityId", MethodType.methodType(int.class)
            );
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolveNextEntityIdStatic() {
        try {
            return MethodHandles.publicLookup().findStatic(
                Entity.class, "nextEntityId", MethodType.methodType(int.class)
            );
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle findAttributesSnapshotCtor() {
        try {
            return MethodHandles.privateLookupIn(ClientboundUpdateAttributesPacket.class, MethodHandles.lookup())
                .findConstructor(ClientboundUpdateAttributesPacket.class,
                    MethodType.methodType(void.class, int.class, List.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static MethodHandle resolvePositionPathOf() {
        Class<?> pathClass = findClassOrNull("net.minecraft.world.entity.PositionPath");
        if (pathClass == null) return null;
        try {
            return MethodHandles.publicLookup().findStatic(
                pathClass, "of", MethodType.methodType(pathClass, Vec3.class)
            ).asType(MethodType.methodType(Object.class, Vec3.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolvePositionSync6Ctor() {
        Class<?> pathClass = findClassOrNull("net.minecraft.world.entity.PositionPath");
        if (pathClass == null) return null;
        try {
            return MethodHandles.publicLookup().findConstructor(
                ClientboundEntityPositionSyncPacket.class,
                MethodType.methodType(void.class, int.class, pathClass,
                    float.class, float.class, float.class, boolean.class)
            ).asType(MethodType.methodType(ClientboundEntityPositionSyncPacket.class,
                int.class, Object.class, float.class, float.class, float.class, boolean.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolvePositionSync5Ctor() {
        Class<?> pathClass = findClassOrNull("net.minecraft.world.entity.PositionPath");
        if (pathClass == null) return null;
        try {
            return MethodHandles.publicLookup().findConstructor(
                ClientboundEntityPositionSyncPacket.class,
                MethodType.methodType(void.class, int.class, pathClass, float.class, float.class, boolean.class)
            ).asType(MethodType.methodType(ClientboundEntityPositionSyncPacket.class,
                int.class, Object.class, float.class, float.class, boolean.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolvePositionMoveRotCtor() {
        Class<?> pmrClass = findClassOrNull("net.minecraft.world.entity.PositionMoveRotation");
        if (pmrClass == null) return null;
        try {
            return MethodHandles.publicLookup().findConstructor(
                pmrClass, MethodType.methodType(void.class, Vec3.class, Vec3.class, float.class, float.class)
            ).asType(MethodType.methodType(Object.class, Vec3.class, Vec3.class, float.class, float.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolvePositionSyncLegacyCtor() {
        Class<?> pmrClass = findClassOrNull("net.minecraft.world.entity.PositionMoveRotation");
        if (pmrClass == null) return null;
        try {
            return MethodHandles.publicLookup().findConstructor(
                ClientboundEntityPositionSyncPacket.class,
                MethodType.methodType(void.class, int.class, pmrClass, boolean.class)
            ).asType(MethodType.methodType(ClientboundEntityPositionSyncPacket.class, int.class, Object.class, boolean.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolveTryEncodeDelta() {
        if (VEC_DELTA_CLASS == null) return null;
        try {
            return MethodHandles.publicLookup().findVirtual(
                VecDeltaCodec.class, "tryEncode", MethodType.methodType(VEC_DELTA_CLASS, Vec3.class)
            ).asType(MethodType.methodType(Object.class, VecDeltaCodec.class, Vec3.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolveMovePosDeltaCtor() {
        if (VEC_DELTA_CLASS == null) return null;
        try {
            return MethodHandles.publicLookup().findConstructor(
                ClientboundMoveEntityPacket.Pos.class,
                MethodType.methodType(void.class, int.class, VEC_DELTA_CLASS, boolean.class)
            ).asType(MethodType.methodType(Packet.class, int.class, Object.class, boolean.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolveMovePosRotDeltaCtor() {
        if (VEC_DELTA_CLASS == null) return null;
        try {
            return MethodHandles.publicLookup().findConstructor(
                ClientboundMoveEntityPacket.PosRot.class,
                MethodType.methodType(void.class, int.class, VEC_DELTA_CLASS, byte.class, byte.class, boolean.class)
            ).asType(MethodType.methodType(Packet.class, int.class, Object.class, byte.class, byte.class, boolean.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolveMovePosShortCtor() {
        try {
            return MethodHandles.publicLookup().findConstructor(
                ClientboundMoveEntityPacket.Pos.class,
                MethodType.methodType(void.class, int.class, short.class, short.class, short.class, boolean.class)
            ).asType(MethodType.methodType(Packet.class, int.class, short.class, short.class, short.class, boolean.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolveMovePosRotShortCtor() {
        try {
            return MethodHandles.publicLookup().findConstructor(
                ClientboundMoveEntityPacket.PosRot.class,
                MethodType.methodType(void.class, int.class, short.class, short.class, short.class, byte.class, byte.class, boolean.class)
            ).asType(MethodType.methodType(Packet.class, int.class, short.class, short.class, short.class, byte.class, byte.class, boolean.class));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static MethodHandle resolveRotateHeadCtor() {
        try {
            return MethodHandles.privateLookupIn(ClientboundRotateHeadPacket.class, MethodHandles.lookup())
                .findConstructor(ClientboundRotateHeadPacket.class, MethodType.methodType(void.class, int.class, byte.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    static int nextEntityId(ServerLevel level) {
        try {
            if (level != null && NEXT_ENTITY_ID_LEVEL != null) {
                return (int) NEXT_ENTITY_ID_LEVEL.invokeExact(level);
            }
            if (NEXT_ENTITY_ID_STATIC != null) {
                return (int) NEXT_ENTITY_ID_STATIC.invokeExact();
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable ignored) {}
        return FALLBACK_ENTITY_IDS.incrementAndGet();
    }

    static boolean isPlayer(ClientboundAddEntityPacket packet) {
        try {
            return ADD_ENTITY_GET_TYPE.invokeExact(packet) == PLAYER_ENTITY_TYPE;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot inspect entity type", t);
        }
    }

    static IntList removeEntityIds(ClientboundRemoveEntitiesPacket packet) {
        try {
            return (IntList) REMOVE_ENTITY_IDS.invokeExact(packet);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot read remove entity IDs", t);
        }
    }

    static ClientboundAddEntityPacket addEntity(int replicaId, UUID uuid, double x, double y, double z,
                                                float pitch, float yaw, float headYaw) {
        try {
            return (ClientboundAddEntityPacket) ADD_ENTITY_CTOR.invokeExact(
                replicaId, uuid, x, y, z, pitch, yaw, PLAYER_ENTITY_TYPE, 0, Vec3.ZERO, (double) headYaw
            );
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot construct ClientboundAddEntityPacket", t);
        }
    }

    static ClientboundSetEntityDataPacket entityData(int replicaId, byte flags, byte livingFlags, Pose pose,
                                                     HumanoidArm mainHand, byte skinParts) {
        List<SynchedEntityData.DataValue<?>> values = new ArrayList<>(5);
        if (DATA_SHARED_FLAGS != null) values.add(SynchedEntityData.DataValue.create(DATA_SHARED_FLAGS, flags));
        if (DATA_LIVING_FLAGS != null) values.add(SynchedEntityData.DataValue.create(DATA_LIVING_FLAGS, livingFlags));
        if (DATA_POSE != null && pose != null) values.add(SynchedEntityData.DataValue.create(DATA_POSE, pose));
        if (DATA_MAIN_HAND != null && mainHand != null) {
            values.add(SynchedEntityData.DataValue.create(DATA_MAIN_HAND, mainHand));
        }
        if (DATA_SKIN_PARTS != null) values.add(SynchedEntityData.DataValue.create(DATA_SKIN_PARTS, skinParts));
        return values.isEmpty() ? null : new ClientboundSetEntityDataPacket(replicaId, values);
    }

    static ClientboundSetEntityDataPacket entityDataDiff(
            int replicaId,
            byte prevFlags, byte prevLivingFlags, Pose prevPose, HumanoidArm prevMainHand, byte prevSkinParts,
            byte flags, byte livingFlags, Pose pose, HumanoidArm mainHand, byte skinParts) {
        List<SynchedEntityData.DataValue<?>> values = null;
        if (DATA_SHARED_FLAGS != null && flags != prevFlags) {
            values = new ArrayList<>(4);
            values.add(SynchedEntityData.DataValue.create(DATA_SHARED_FLAGS, flags));
        }
        if (DATA_LIVING_FLAGS != null && livingFlags != prevLivingFlags) {
            if (values == null) values = new ArrayList<>(4);
            values.add(SynchedEntityData.DataValue.create(DATA_LIVING_FLAGS, livingFlags));
        }
        if (DATA_POSE != null && pose != null && pose != prevPose) {
            if (values == null) values = new ArrayList<>(3);
            values.add(SynchedEntityData.DataValue.create(DATA_POSE, pose));
        }
        if (DATA_MAIN_HAND != null && mainHand != null && mainHand != prevMainHand) {
            if (values == null) values = new ArrayList<>(2);
            values.add(SynchedEntityData.DataValue.create(DATA_MAIN_HAND, mainHand));
        }
        if (DATA_SKIN_PARTS != null && skinParts != prevSkinParts) {
            if (values == null) values = new ArrayList<>(1);
            values.add(SynchedEntityData.DataValue.create(DATA_SKIN_PARTS, skinParts));
        }
        return values == null ? null : new ClientboundSetEntityDataPacket(replicaId, values);
    }

    static ClientboundUpdateAttributesPacket scaleAttribute(int replicaId, double scale) {
        if (ATTRIBUTES_SNAPSHOT_CTOR != null) {
            try {
                List<ClientboundUpdateAttributesPacket.AttributeSnapshot> list = List.of(
                    new ClientboundUpdateAttributesPacket.AttributeSnapshot(Attributes.SCALE, scale, List.of())
                );
                return (ClientboundUpdateAttributesPacket) ATTRIBUTES_SNAPSHOT_CTOR.invokeExact(replicaId, list);
            } catch (Throwable ignored) {}
        }
        var instance = new AttributeInstance(Attributes.SCALE, ignored -> {});
        instance.setBaseValue(scale);
        return new ClientboundUpdateAttributesPacket(replicaId, List.of(instance));
    }

    // Caller has already verified msg.getClass() == INBOUND_SWING_CLASS.
    public static boolean isInboundSwingOffHand(Object msg) {
        if (!INBOUND_SWING_HAS_HAND) return false;
        try {
            return ((InteractionHand) SERVERBOUND_SWING_HAND.invokeExact(msg)) == InteractionHand.OFF_HAND;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // Returns -1 if not an inbound swing packet, 0 for main hand, 1 for off hand.
    public static int inboundSwingHand(Object msg) {
        if (msg == null || msg.getClass() != INBOUND_SWING_CLASS) return -1;
        return isInboundSwingOffHand(msg) ? 1 : 0;
    }

    // Returns -1 if not an outbound self-swing packet, 0 for main hand, 1 for off hand.
    public static int outboundSelfSwingHand(Object msg, int selfEntityId) {
        if (selfEntityId < 0 || msg == null || msg.getClass() != OUTBOUND_SWING_CLASS) return -1;
        if (OUTBOUND_USES_SWING_PACKET) {
            try {
                if ((int) CLIENTBOUND_SWING_ID.invokeExact(msg) != selfEntityId) return -1;
                return ((InteractionHand) CLIENTBOUND_SWING_HAND.invokeExact(msg)) == InteractionHand.OFF_HAND ? 1 : 0;
            } catch (Throwable ignored) {
                return -1;
            }
        }
        ClientboundAnimatePacket anim = (ClientboundAnimatePacket) msg;
        if (anim.getId() != selfEntityId) return -1;
        int action = anim.getAction();
        if (action == 0) return 0; // SWING_MAIN_HAND
        if (action == 3) return 1; // SWING_OFF_HAND
        return -1;
    }

    static Packet<? super ClientGamePacketListener> swingPacket(int replicaId, boolean offHand) {
        if (CLIENTBOUND_SWING_CTOR != null) {
            try {
                InteractionHand hand = offHand ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
                @SuppressWarnings("unchecked")
                var pkt = (Packet<? super ClientGamePacketListener>) CLIENTBOUND_SWING_CTOR.invokeExact(
                    replicaId, hand, DEFAULT_SWING_ANIMATION
                );
                return pkt;
            } catch (Throwable ignored) {}
        }
        FriendlyByteBuf buf = ROTATE_HEAD_BUF.get();
        buf.clear();
        buf.writeVarInt(replicaId);
        buf.writeByte(offHand ? 3 : 0);
        return ClientboundAnimatePacket.STREAM_CODEC.decode(buf);
    }

    static ClientboundRotateHeadPacket rotateHead(int replicaId, byte headYawByte) {
        if (ROTATE_HEAD_CTOR != null) {
            try {
                return (ClientboundRotateHeadPacket) ROTATE_HEAD_CTOR.invokeExact(replicaId, headYawByte);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable ignored) {}
        }
        var buf = ROTATE_HEAD_BUF.get();
        buf.clear();
        buf.writeVarInt(replicaId);
        buf.writeByte(headYawByte);
        return ClientboundRotateHeadPacket.STREAM_CODEC.decode(buf);
    }

    static ClientboundEntityPositionSyncPacket positionSync(int replicaId, double x, double y, double z,
                                                            float yaw, float pitch, float headYaw, boolean onGround) {
        try {
            Vec3 pos = new Vec3(x, y, z);
            if (POSITION_SYNC_6_CTOR != null && POSITION_PATH_OF != null) {
                Object path = POSITION_PATH_OF.invokeExact(pos);
                return (ClientboundEntityPositionSyncPacket) POSITION_SYNC_6_CTOR.invokeExact(
                    replicaId, path, yaw, pitch, headYaw, onGround
                );
            }
            if (POSITION_SYNC_5_CTOR != null && POSITION_PATH_OF != null) {
                Object path = POSITION_PATH_OF.invokeExact(pos);
                return (ClientboundEntityPositionSyncPacket) POSITION_SYNC_5_CTOR.invokeExact(
                    replicaId, path, yaw, pitch, onGround
                );
            }
            if (POSITION_SYNC_LEGACY_CTOR != null && POSITION_MOVE_ROT_CTOR != null) {
                Object pmr = POSITION_MOVE_ROT_CTOR.invokeExact(pos, Vec3.ZERO, yaw, pitch);
                return (ClientboundEntityPositionSyncPacket) POSITION_SYNC_LEGACY_CTOR.invokeExact(
                    replicaId, pmr, onGround
                );
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot construct ClientboundEntityPositionSyncPacket", t);
        }
        throw new IllegalStateException("No compatible ClientboundEntityPositionSyncPacket constructor");
    }

    // Attempts compact relative movement (<8 blocks) and advances codec.base to the quantized position.
    // Returns null if delta exceeds relative encoding range (caller should fall back to positionSync).
    static Packet<?> tryRelativeMove(int replicaId, VecDeltaCodec codec, Vec3 targetPos,
                                     boolean rotChanged, byte yawByte, byte pitchByte, boolean onGround) {
        try {
            if (TRY_ENCODE_DELTA != null && MOVE_POS_DELTA_CTOR != null && MOVE_POS_ROT_DELTA_CTOR != null) {
                Object delta = TRY_ENCODE_DELTA.invokeExact(codec, targetPos);
                if (delta == null) return null;
                long qx = codec.encodeX(targetPos);
                long qy = codec.encodeY(targetPos);
                long qz = codec.encodeZ(targetPos);
                codec.setBase(codec.decode(qx, qy, qz));
                return rotChanged
                    ? (Packet<?>) MOVE_POS_ROT_DELTA_CTOR.invokeExact(replicaId, delta, yawByte, pitchByte, onGround)
                    : (Packet<?>) MOVE_POS_DELTA_CTOR.invokeExact(replicaId, delta, onGround);
            }
            if (MOVE_POS_SHORT_CTOR != null && MOVE_POS_ROT_SHORT_CTOR != null) {
                long qx = codec.encodeX(targetPos);
                long qy = codec.encodeY(targetPos);
                long qz = codec.encodeZ(targetPos);
                if (qx < Short.MIN_VALUE || qx > Short.MAX_VALUE
                    || qy < Short.MIN_VALUE || qy > Short.MAX_VALUE
                    || qz < Short.MIN_VALUE || qz > Short.MAX_VALUE) {
                    return null;
                }
                codec.setBase(codec.decode(qx, qy, qz));
                return rotChanged
                    ? (Packet<?>) MOVE_POS_ROT_SHORT_CTOR.invokeExact(replicaId, (short) qx, (short) qy, (short) qz, yawByte, pitchByte, onGround)
                    : (Packet<?>) MOVE_POS_SHORT_CTOR.invokeExact(replicaId, (short) qx, (short) qy, (short) qz, onGround);
            }
            return null;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot construct ClientboundMoveEntityPacket", t);
        }
    }

    static ClientboundMoveEntityPacket.Rot moveRot(int replicaId, byte yawByte, byte pitchByte, boolean onGround) {
        return new ClientboundMoveEntityPacket.Rot(replicaId, yawByte, pitchByte, onGround);
    }

    static ClientboundRemoveEntitiesPacket removeEntities(int replicaId) {
        return new ClientboundRemoveEntitiesPacket(replicaId);
    }

    static ClientboundRemoveEntitiesPacket removeEntities(IntList replicaIds) {
        return new ClientboundRemoveEntitiesPacket(replicaIds);
    }

    static ClientboundSetEquipmentPacket equipmentSpawn(int replicaId, ItemStack[] strippedSlots) {
        if (strippedSlots == null) return null;
        List<Pair<EquipmentSlot, ItemStack>> list = null;
        int len = Math.min(EQUIPMENT_SLOTS.length, strippedSlots.length);
        for (int i = 0; i < len; i++) {
            ItemStack item = strippedSlots[i];
            if (item != null && !item.isEmpty()) {
                if (list == null) list = new ArrayList<>(len - i);
                list.add(Pair.of(EQUIPMENT_SLOTS[i], item));
            }
        }
        return list == null ? null : new ClientboundSetEquipmentPacket(replicaId, list);
    }

    static ClientboundSetEquipmentPacket equipmentDiff(int replicaId, ItemStack[] prevSlots, ItemStack[] nextSlots) {
        List<Pair<EquipmentSlot, ItemStack>> list = null;
        for (int i = 0; i < EQUIPMENT_SLOTS.length; i++) {
            ItemStack prev = (prevSlots != null && i < prevSlots.length) ? prevSlots[i] : null;
            ItemStack next = (nextSlots != null && i < nextSlots.length) ? nextSlots[i] : null;
            if (prev == next) continue;
            boolean prevEmpty = prev == null || prev.isEmpty();
            boolean nextEmpty = next == null || next.isEmpty();
            if (prevEmpty && nextEmpty) continue;
            if (prevEmpty || nextEmpty || !ItemStack.matches(prev, next)) {
                if (list == null) list = new ArrayList<>(EQUIPMENT_SLOTS.length - i);
                list.add(Pair.of(EQUIPMENT_SLOTS[i], nextEmpty ? ItemStack.EMPTY : next));
            }
        }
        return list == null ? null : new ClientboundSetEquipmentPacket(replicaId, list);
    }

    public static ClientboundBundlePacket bundle(List<Packet<? super ClientGamePacketListener>> packets) {
        return new ClientboundBundlePacket(packets);
    }

    static boolean isReplicaInteraction(Object msg, IntOpenHashSet replicaIds) {
        if (msg instanceof ServerboundInteractPacket interact) {
            return replicaIds.contains(interact.entityId());
        }
        if (msg instanceof ServerboundAttackPacket attack) {
            return replicaIds.contains(attack.entityId());
        }
        return false;
    }

    // Keep only visual appearance components (item type, dye, armor trim, custom model, skull/banner, glint)
    // and drop heavy lore, enchants, names, durability, and custom plugin NBT.
    static ItemStack stripVisual(ItemStack source) {
        if (source == null || source.isEmpty()) return ItemStack.EMPTY;
        ItemStack copy = new ItemStack(source.getItem(), 1);
        copyComponent(source, copy, DataComponents.DYED_COLOR);
        copyComponent(source, copy, DataComponents.TRIM);
        copyComponent(source, copy, DataComponents.CUSTOM_MODEL_DATA);
        copyComponent(source, copy, DataComponents.ITEM_MODEL);
        copyComponent(source, copy, DataComponents.EQUIPPABLE);
        copyComponent(source, copy, DataComponents.PROFILE);
        copyComponent(source, copy, DataComponents.BANNER_PATTERNS);
        copyComponent(source, copy, DataComponents.BASE_COLOR);
        if (source.hasFoil()) {
            copy.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        }
        return copy;
    }

    private static <T> void copyComponent(ItemStack from, ItemStack to, DataComponentType<T> type) {
        if (type == null) return;
        T value = from.get(type);
        if (value != null) to.set(type, value);
    }

    static byte readSharedFlags(Entity entity) {
        return DATA_SHARED_FLAGS != null ? entity.getEntityData().get(DATA_SHARED_FLAGS) : 0;
    }

    static byte readLivingFlags(LivingEntity entity) {
        return DATA_LIVING_FLAGS != null ? entity.getEntityData().get(DATA_LIVING_FLAGS) : 0;
    }

    static byte readSkinParts(Avatar avatar) {
        return DATA_SKIN_PARTS != null ? avatar.getEntityData().get(DATA_SKIN_PARTS) : 0x7F;
    }

    static double readScale(LivingEntity entity) {
        return entity.getAttributeValue(Attributes.SCALE);
    }
}
