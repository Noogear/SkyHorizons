package dev.skyhorizons.nms;

import com.mojang.datafixers.util.Pair;
import dev.skyhorizons.core.ScratchPool;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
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
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static java.lang.invoke.MethodType.methodType;

/**
 * Cross-version (MC 26.1–26.4) entity packet factory and inspector for far-player replicas.
 * Resolves all version-specific handles once at class init via {@link ReflectionKit}.
 */
public final class NmsEntityPackets {
    public static final EquipmentSlot[] EQUIPMENT_SLOTS = {
        EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
        EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private static final AtomicInteger FALLBACK_ENTITY_IDS = new AtomicInteger(1_000_000_000);
    private static final ScratchPool<FriendlyByteBuf> SCRATCH_BUF =
        ScratchPool.of(() -> new FriendlyByteBuf(Unpooled.buffer(8)), FriendlyByteBuf::release);

    private static final EntityDataAccessor<Byte> DATA_SHARED_FLAGS = findAccessor(Entity.class, "DATA_SHARED_FLAGS_ID");
    private static final EntityDataAccessor<Pose> DATA_POSE = findAccessor(Entity.class, "DATA_POSE");
    private static final EntityDataAccessor<Byte> DATA_LIVING_FLAGS = findAccessor(LivingEntity.class, "DATA_LIVING_ENTITY_FLAGS");
    private static final EntityDataAccessor<HumanoidArm> DATA_MAIN_HAND = findAccessor(Avatar.class, "DATA_PLAYER_MAIN_HAND");
    private static final EntityDataAccessor<Byte> DATA_SKIN_PARTS = findAccessor(Avatar.class, "DATA_PLAYER_MODE_CUSTOMISATION");

    private static final Class<?> ENTITY_TYPE_CLS = requireClass("net.minecraft.world.entity.EntityType");
    private static final Object PLAYER_ENTITY_TYPE = resolvePlayerEntityType();
    private static final MethodHandle ADD_ENTITY_CTOR = requireHandle("ClientboundAddEntityPacket ctor",
        ReflectionKit.findConstructorAs(ClientboundAddEntityPacket.class,
            methodType(void.class, int.class, UUID.class, double.class, double.class, double.class, float.class, float.class, ENTITY_TYPE_CLS, int.class, Vec3.class, double.class),
            methodType(ClientboundAddEntityPacket.class, int.class, UUID.class, double.class, double.class, double.class, float.class, float.class, Object.class, int.class, Vec3.class, double.class)));
    private static final MethodHandle ADD_ENTITY_GET_TYPE = requireHandle("ClientboundAddEntityPacket.getType",
        ReflectionKit.findVirtualAs(ClientboundAddEntityPacket.class, methodType(ENTITY_TYPE_CLS), methodType(Object.class, ClientboundAddEntityPacket.class), "getType"));
    private static final MethodHandle REMOVE_ENTITY_IDS = requireHandle("ClientboundRemoveEntitiesPacket.entityIds",
        ReflectionKit.findVirtual(ClientboundRemoveEntitiesPacket.class, methodType(IntList.class), "entityIds", "getEntityIds"));
    private static final MethodHandle NEXT_ENTITY_ID_LEVEL = ReflectionKit.findVirtual(ServerLevel.class, methodType(int.class), "getNextEntityId");
    private static final MethodHandle NEXT_ENTITY_ID_STATIC = ReflectionKit.findStatic(Entity.class, methodType(int.class), "nextEntityId");
    private static final MethodHandle ATTRIBUTES_SNAPSHOT_CTOR = ReflectionKit.findPrivateConstructor(
        ClientboundUpdateAttributesPacket.class, methodType(void.class, int.class, List.class));
    private static final MethodHandle ROTATE_HEAD_CTOR = ReflectionKit.findPrivateConstructor(
        ClientboundRotateHeadPacket.class, methodType(void.class, int.class, byte.class));

    // Position sync: 26.4 (6-arg PositionPath+headYaw) / 26.3 (5-arg PositionPath) / 26.1 (PositionMoveRotation)
    private static final Class<?> PATH_CLS = ReflectionKit.findClass("net.minecraft.world.entity.PositionPath");
    private static final Class<?> PMR_CLS = ReflectionKit.findClass("net.minecraft.world.entity.PositionMoveRotation");
    private static final MethodHandle POSITION_PATH_OF = PATH_CLS == null ? null : ReflectionKit.findStaticAs(
        PATH_CLS, methodType(PATH_CLS, Vec3.class), methodType(Object.class, Vec3.class), "of");
    private static final MethodHandle POSITION_SYNC_6_CTOR = PATH_CLS == null ? null : ReflectionKit.findConstructorAs(
        ClientboundEntityPositionSyncPacket.class,
        methodType(void.class, int.class, PATH_CLS, float.class, float.class, float.class, boolean.class),
        methodType(ClientboundEntityPositionSyncPacket.class, int.class, Object.class, float.class, float.class, float.class, boolean.class));
    private static final MethodHandle POSITION_SYNC_5_CTOR = PATH_CLS == null ? null : ReflectionKit.findConstructorAs(
        ClientboundEntityPositionSyncPacket.class,
        methodType(void.class, int.class, PATH_CLS, float.class, float.class, boolean.class),
        methodType(ClientboundEntityPositionSyncPacket.class, int.class, Object.class, float.class, float.class, boolean.class));
    private static final MethodHandle POSITION_MOVE_ROT_CTOR = PMR_CLS == null ? null : ReflectionKit.findConstructorAs(
        PMR_CLS, methodType(void.class, Vec3.class, Vec3.class, float.class, float.class),
        methodType(Object.class, Vec3.class, Vec3.class, float.class, float.class));
    private static final MethodHandle POSITION_SYNC_LEGACY_CTOR = PMR_CLS == null ? null : ReflectionKit.findConstructorAs(
        ClientboundEntityPositionSyncPacket.class, methodType(void.class, int.class, PMR_CLS, boolean.class),
        methodType(ClientboundEntityPositionSyncPacket.class, int.class, Object.class, boolean.class));
    public static final boolean POSITION_SYNC_HAS_HEAD_YAW = POSITION_SYNC_6_CTOR != null;

    // Relative movement: 26.3+ VecDelta vs 26.1 short delta
    private static final Class<?> VEC_DELTA_CLS = ReflectionKit.findClass("net.minecraft.network.protocol.game.VecDelta");
    private static final MethodHandle TRY_ENCODE_DELTA = VEC_DELTA_CLS == null ? null : ReflectionKit.findVirtualAs(
        VecDeltaCodec.class, methodType(VEC_DELTA_CLS, Vec3.class), methodType(Object.class, VecDeltaCodec.class, Vec3.class), "tryEncode");
    private static final MethodHandle MOVE_POS_DELTA_CTOR = VEC_DELTA_CLS == null ? null : ReflectionKit.findConstructorAs(
        ClientboundMoveEntityPacket.Pos.class, methodType(void.class, int.class, VEC_DELTA_CLS, boolean.class),
        methodType(Packet.class, int.class, Object.class, boolean.class));
    private static final MethodHandle MOVE_POS_ROT_DELTA_CTOR = VEC_DELTA_CLS == null ? null : ReflectionKit.findConstructorAs(
        ClientboundMoveEntityPacket.PosRot.class, methodType(void.class, int.class, VEC_DELTA_CLS, byte.class, byte.class, boolean.class),
        methodType(Packet.class, int.class, Object.class, byte.class, byte.class, boolean.class));
    private static final MethodHandle MOVE_POS_SHORT_CTOR = ReflectionKit.findConstructorAs(
        ClientboundMoveEntityPacket.Pos.class, methodType(void.class, int.class, short.class, short.class, short.class, boolean.class),
        methodType(Packet.class, int.class, short.class, short.class, short.class, boolean.class));
    private static final MethodHandle MOVE_POS_ROT_SHORT_CTOR = ReflectionKit.findConstructorAs(
        ClientboundMoveEntityPacket.PosRot.class, methodType(void.class, int.class, short.class, short.class, short.class, byte.class, byte.class, boolean.class),
        methodType(Packet.class, int.class, short.class, short.class, short.class, byte.class, byte.class, boolean.class));

    // Swing packets: 26.4 ClientboundSwingAnimationPacket/ServerboundPunchPacket vs 26.1–26.3 Animate/Swing
    private static final Class<?> SB_SWING_CLS = ReflectionKit.findClass("net.minecraft.network.protocol.game.ServerboundSwingPacket");
    private static final MethodHandle SB_SWING_HAND = ReflectionKit.findVirtualAs(SB_SWING_CLS, methodType(InteractionHand.class), methodType(InteractionHand.class, Object.class), "getHand");
    private static final Class<?> SB_PUNCH_CLS = ReflectionKit.findClass("net.minecraft.network.protocol.game.ServerboundPunchPacket");
    public static final Class<?> INBOUND_SWING_CLASS = (SB_SWING_CLS != null && SB_SWING_HAND != null) ? SB_SWING_CLS : SB_PUNCH_CLS;
    private static final boolean INBOUND_SWING_HAS_HAND = SB_SWING_CLS != null && SB_SWING_HAND != null;

    private static final Class<?> CB_SWING_CLS = ReflectionKit.findClass("net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket");
    private static final MethodHandle CB_SWING_ID = ReflectionKit.findVirtualAs(CB_SWING_CLS, methodType(int.class), methodType(int.class, Object.class), "entityId");
    private static final MethodHandle CB_SWING_HAND = ReflectionKit.findVirtualAs(CB_SWING_CLS, methodType(InteractionHand.class), methodType(InteractionHand.class, Object.class), "hand");
    private static final boolean OUTBOUND_USES_SWING_PACKET = CB_SWING_CLS != null && CB_SWING_ID != null && CB_SWING_HAND != null;
    public static final Class<?> OUTBOUND_SWING_CLASS = OUTBOUND_USES_SWING_PACKET ? CB_SWING_CLS : ClientboundAnimatePacket.class;
    private static final Object DEFAULT_SWING_ANIM = ReflectionKit.readStaticField(
        ReflectionKit.findClass("net.minecraft.world.item.component.SwingAnimation"), "DEFAULT");
    private static final MethodHandle CB_SWING_CTOR = (CB_SWING_CLS == null || DEFAULT_SWING_ANIM == null) ? null : ReflectionKit.findConstructorAs(
        CB_SWING_CLS, methodType(void.class, int.class, InteractionHand.class, DEFAULT_SWING_ANIM.getClass()),
        methodType(Packet.class, int.class, InteractionHand.class, Object.class));

    private NmsEntityPackets() {}

    private static Class<?> requireClass(String name) {
        Class<?> c = ReflectionKit.findClass(name);
        if (c == null) throw new IllegalStateException("Missing class: " + name);
        return c;
    }

    private static MethodHandle requireHandle(String label, MethodHandle mh) {
        if (mh == null) throw new IllegalStateException("Missing handle: " + label);
        return mh;
    }

    @SuppressWarnings("unchecked")
    private static <T> EntityDataAccessor<T> findAccessor(Class<?> owner, String field) {
        return (EntityDataAccessor<T>) ReflectionKit.readStaticField(owner, field);
    }

    private static Object resolvePlayerEntityType() {
        for (String holder : new String[]{"net.minecraft.world.entity.EntityTypes", "net.minecraft.world.entity.EntityType"}) {
            Object val = ReflectionKit.readStaticField(ReflectionKit.findClass(holder), "PLAYER");
            if (val != null) return val;
        }
        throw new IllegalStateException("Cannot resolve PLAYER EntityType");
    }

    public static int nextEntityId(ServerLevel level) {
        try {
            if (level != null && NEXT_ENTITY_ID_LEVEL != null) return (int) NEXT_ENTITY_ID_LEVEL.invokeExact(level);
            if (NEXT_ENTITY_ID_STATIC != null) return (int) NEXT_ENTITY_ID_STATIC.invokeExact();
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable ignored) {}
        return FALLBACK_ENTITY_IDS.incrementAndGet();
    }

    public static boolean isPlayer(ClientboundAddEntityPacket packet) {
        try { return ADD_ENTITY_GET_TYPE.invokeExact(packet) == PLAYER_ENTITY_TYPE; }
        catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException("Cannot inspect entity type", t); }
    }

    public static IntList removeEntityIds(ClientboundRemoveEntitiesPacket packet) {
        try { return (IntList) REMOVE_ENTITY_IDS.invokeExact(packet); }
        catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException("Cannot read remove entity IDs", t); }
    }

    public static ClientboundAddEntityPacket addEntity(int replicaId, UUID uuid, double x, double y, double z, float pitch, float yaw, float headYaw) {
        try {
            return (ClientboundAddEntityPacket) ADD_ENTITY_CTOR.invokeExact(
                replicaId, uuid, x, y, z, pitch, yaw, PLAYER_ENTITY_TYPE, 0, Vec3.ZERO, (double) headYaw);
        } catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException("Cannot construct ClientboundAddEntityPacket", t); }
    }

    public static ClientboundSetEntityDataPacket entityData(int replicaId, byte flags, byte livingFlags, Pose pose, HumanoidArm mainHand, byte skinParts) {
        List<SynchedEntityData.DataValue<?>> values = new ArrayList<>(5);
        if (DATA_SHARED_FLAGS != null) values.add(SynchedEntityData.DataValue.create(DATA_SHARED_FLAGS, flags));
        if (DATA_LIVING_FLAGS != null) values.add(SynchedEntityData.DataValue.create(DATA_LIVING_FLAGS, livingFlags));
        if (DATA_POSE != null && pose != null) values.add(SynchedEntityData.DataValue.create(DATA_POSE, pose));
        if (DATA_MAIN_HAND != null && mainHand != null) values.add(SynchedEntityData.DataValue.create(DATA_MAIN_HAND, mainHand));
        if (DATA_SKIN_PARTS != null) values.add(SynchedEntityData.DataValue.create(DATA_SKIN_PARTS, skinParts));
        return values.isEmpty() ? null : new ClientboundSetEntityDataPacket(replicaId, values);
    }

    public static ClientboundSetEntityDataPacket entityDataDiff(
        int replicaId,
        byte prevFlags, byte prevLivingFlags, Pose prevPose, HumanoidArm prevMainHand, byte prevSkinParts,
        byte flags, byte livingFlags, Pose pose, HumanoidArm mainHand, byte skinParts
    ) {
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

    public static ClientboundUpdateAttributesPacket scaleAttribute(int replicaId, double scale) {
        if (ATTRIBUTES_SNAPSHOT_CTOR != null) {
            try {
                List<ClientboundUpdateAttributesPacket.AttributeSnapshot> list = List.of(
                    new ClientboundUpdateAttributesPacket.AttributeSnapshot(Attributes.SCALE, scale, List.of()));
                return (ClientboundUpdateAttributesPacket) ATTRIBUTES_SNAPSHOT_CTOR.invokeExact(replicaId, list);
            } catch (Error e) { throw e; } catch (Throwable ignored) {}
        }
        var instance = new AttributeInstance(Attributes.SCALE, ignored -> {});
        instance.setBaseValue(scale);
        return new ClientboundUpdateAttributesPacket(replicaId, List.of(instance));
    }

    public static int inboundSwingHand(Object msg) {
        if (msg == null || msg.getClass() != INBOUND_SWING_CLASS) return -1;
        if (!INBOUND_SWING_HAS_HAND) return 0;
        try { return ((InteractionHand) SB_SWING_HAND.invokeExact(msg)) == InteractionHand.OFF_HAND ? 1 : 0; }
        catch (Error e) { throw e; } catch (Throwable ignored) { return 0; }
    }

    public static int outboundSelfSwingHand(Object msg, int selfEntityId) {
        if (selfEntityId < 0 || msg == null || msg.getClass() != OUTBOUND_SWING_CLASS) return -1;
        if (OUTBOUND_USES_SWING_PACKET) {
            try {
                if ((int) CB_SWING_ID.invokeExact(msg) != selfEntityId) return -1;
                return ((InteractionHand) CB_SWING_HAND.invokeExact(msg)) == InteractionHand.OFF_HAND ? 1 : 0;
            } catch (Error e) { throw e; } catch (Throwable ignored) { return -1; }
        }
        ClientboundAnimatePacket anim = (ClientboundAnimatePacket) msg;
        if (anim.getId() != selfEntityId) return -1;
        return anim.getAction() == 0 ? 0 : (anim.getAction() == 3 ? 1 : -1);
    }

    @SuppressWarnings("unchecked")
    public static Packet<? super ClientGamePacketListener> swingPacket(int replicaId, boolean offHand) {
        if (CB_SWING_CTOR != null) {
            try {
                return (Packet<? super ClientGamePacketListener>) CB_SWING_CTOR.invokeExact(
                    replicaId, offHand ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND, DEFAULT_SWING_ANIM);
            } catch (Error e) { throw e; } catch (Throwable ignored) {}
        }
        FriendlyByteBuf buf = SCRATCH_BUF.get();
        buf.clear();
        buf.writeVarInt(replicaId);
        buf.writeByte(offHand ? 3 : 0);
        return ClientboundAnimatePacket.STREAM_CODEC.decode(buf);
    }

    public static ClientboundRotateHeadPacket rotateHead(int replicaId, byte headYawByte) {
        if (ROTATE_HEAD_CTOR != null) {
            try { return (ClientboundRotateHeadPacket) ROTATE_HEAD_CTOR.invokeExact(replicaId, headYawByte); }
            catch (RuntimeException | Error e) { throw e; } catch (Throwable ignored) {}
        }
        FriendlyByteBuf buf = SCRATCH_BUF.get();
        buf.clear();
        buf.writeVarInt(replicaId);
        buf.writeByte(headYawByte);
        return ClientboundRotateHeadPacket.STREAM_CODEC.decode(buf);
    }

    public static ClientboundEntityPositionSyncPacket positionSync(int replicaId, double x, double y, double z, float yaw, float pitch, float headYaw, boolean onGround) {
        try {
            Vec3 pos = new Vec3(x, y, z);
            if (POSITION_SYNC_6_CTOR != null && POSITION_PATH_OF != null) {
                return (ClientboundEntityPositionSyncPacket) POSITION_SYNC_6_CTOR.invokeExact(
                    replicaId, POSITION_PATH_OF.invokeExact(pos), yaw, pitch, headYaw, onGround);
            }
            if (POSITION_SYNC_5_CTOR != null && POSITION_PATH_OF != null) {
                return (ClientboundEntityPositionSyncPacket) POSITION_SYNC_5_CTOR.invokeExact(
                    replicaId, POSITION_PATH_OF.invokeExact(pos), yaw, pitch, onGround);
            }
            if (POSITION_SYNC_LEGACY_CTOR != null && POSITION_MOVE_ROT_CTOR != null) {
                return (ClientboundEntityPositionSyncPacket) POSITION_SYNC_LEGACY_CTOR.invokeExact(
                    replicaId, POSITION_MOVE_ROT_CTOR.invokeExact(pos, Vec3.ZERO, yaw, pitch), onGround);
            }
        } catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException("Cannot construct ClientboundEntityPositionSyncPacket", t); }
        throw new IllegalStateException("No compatible ClientboundEntityPositionSyncPacket constructor");
    }

    public static Packet<?> tryRelativeMove(int replicaId, VecDeltaCodec codec, Vec3 targetPos, boolean rotChanged, byte yawByte, byte pitchByte, boolean onGround) {
        try {
            if (TRY_ENCODE_DELTA != null && MOVE_POS_DELTA_CTOR != null && MOVE_POS_ROT_DELTA_CTOR != null) {
                Object delta = TRY_ENCODE_DELTA.invokeExact(codec, targetPos);
                if (delta == null) return null;
                codec.setBase(codec.decode(codec.encodeX(targetPos), codec.encodeY(targetPos), codec.encodeZ(targetPos)));
                return rotChanged
                    ? (Packet<?>) MOVE_POS_ROT_DELTA_CTOR.invokeExact(replicaId, delta, yawByte, pitchByte, onGround)
                    : (Packet<?>) MOVE_POS_DELTA_CTOR.invokeExact(replicaId, delta, onGround);
            }
            if (MOVE_POS_SHORT_CTOR != null && MOVE_POS_ROT_SHORT_CTOR != null) {
                long qx = codec.encodeX(targetPos), qy = codec.encodeY(targetPos), qz = codec.encodeZ(targetPos);
                if (qx < Short.MIN_VALUE || qx > Short.MAX_VALUE || qy < Short.MIN_VALUE || qy > Short.MAX_VALUE || qz < Short.MIN_VALUE || qz > Short.MAX_VALUE) {
                    return null;
                }
                codec.setBase(codec.decode(qx, qy, qz));
                return rotChanged
                    ? (Packet<?>) MOVE_POS_ROT_SHORT_CTOR.invokeExact(replicaId, (short) qx, (short) qy, (short) qz, yawByte, pitchByte, onGround)
                    : (Packet<?>) MOVE_POS_SHORT_CTOR.invokeExact(replicaId, (short) qx, (short) qy, (short) qz, onGround);
            }
            return null;
        } catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException("Cannot construct ClientboundMoveEntityPacket", t); }
    }

    public static ClientboundMoveEntityPacket.Rot moveRot(int replicaId, byte yawByte, byte pitchByte, boolean onGround) {
        return new ClientboundMoveEntityPacket.Rot(replicaId, yawByte, pitchByte, onGround);
    }

    public static ClientboundRemoveEntitiesPacket removeEntities(int replicaId) { return new ClientboundRemoveEntitiesPacket(replicaId); }
    public static ClientboundRemoveEntitiesPacket removeEntities(IntList replicaIds) { return new ClientboundRemoveEntitiesPacket(replicaIds); }
    public static ClientboundBundlePacket bundle(List<Packet<? super ClientGamePacketListener>> packets) { return new ClientboundBundlePacket(packets); }

    public static ClientboundSetEquipmentPacket equipmentSpawn(int replicaId, ItemStack[] strippedSlots) {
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

    public static ClientboundSetEquipmentPacket equipmentDiff(int replicaId, ItemStack[] prevSlots, ItemStack[] nextSlots) {
        List<Pair<EquipmentSlot, ItemStack>> list = null;
        for (int i = 0; i < EQUIPMENT_SLOTS.length; i++) {
            ItemStack prev = (prevSlots != null && i < prevSlots.length) ? prevSlots[i] : null;
            ItemStack next = (nextSlots != null && i < nextSlots.length) ? nextSlots[i] : null;
            if (prev == next) continue;
            boolean prevEmpty = prev == null || prev.isEmpty(), nextEmpty = next == null || next.isEmpty();
            if (prevEmpty && nextEmpty) continue;
            if (prevEmpty || nextEmpty || !ItemStack.matches(prev, next)) {
                if (list == null) list = new ArrayList<>(EQUIPMENT_SLOTS.length - i);
                list.add(Pair.of(EQUIPMENT_SLOTS[i], nextEmpty ? ItemStack.EMPTY : next));
            }
        }
        return list == null ? null : new ClientboundSetEquipmentPacket(replicaId, list);
    }

    public static boolean isReplicaInteraction(Object msg, IntOpenHashSet replicaIds) {
        return (msg instanceof ServerboundInteractPacket i && replicaIds.contains(i.entityId()))
            || (msg instanceof ServerboundAttackPacket a && replicaIds.contains(a.entityId()));
    }

    public static byte readSharedFlags(Entity e) { return DATA_SHARED_FLAGS != null ? e.getEntityData().get(DATA_SHARED_FLAGS) : 0; }
    public static byte readLivingFlags(LivingEntity e) { return DATA_LIVING_FLAGS != null ? e.getEntityData().get(DATA_LIVING_FLAGS) : 0; }
    public static byte readSkinParts(Avatar a) { return DATA_SKIN_PARTS != null ? a.getEntityData().get(DATA_SKIN_PARTS) : 0x7F; }
    public static double readScale(LivingEntity e) { return e.getAttributeValue(Attributes.SCALE); }

    private static final DataComponentType<?>[] VISUAL_COMPONENTS = {
        DataComponents.DYED_COLOR, DataComponents.TRIM, DataComponents.CUSTOM_MODEL_DATA,
        DataComponents.ITEM_MODEL, DataComponents.EQUIPPABLE, DataComponents.PROFILE,
        DataComponents.BANNER_PATTERNS, DataComponents.BASE_COLOR
    };

    public static ItemStack stripVisualItem(ItemStack source) {
        if (source == null || source.isEmpty()) return ItemStack.EMPTY;
        ItemStack copy = new ItemStack(source.getItem(), 1);
        for (DataComponentType<?> type : VISUAL_COMPONENTS) copyComponent(source, copy, type);
        if (source.hasFoil()) copy.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        return copy;
    }

    private static <T> void copyComponent(ItemStack from, ItemStack to, DataComponentType<T> type) {
        T v = from.get(type);
        if (v != null) to.set(type, v);
    }

    public static long hashVisualItem(long h, ItemStack stack) {
        if (stack == null || stack.isEmpty()) return (h ^ 0x517cc1b727220a95L) * 0x100000001b3L;
        h = (h ^ System.identityHashCode(stack.getItem())) * 0x100000001b3L;
        h = (h ^ (stack.hasFoil() ? 1L : 0L)) * 0x100000001b3L;
        for (DataComponentType<?> type : VISUAL_COMPONENTS) {
            Object v = stack.get(type);
            if (v != null) h = (h ^ v.hashCode()) * 0x100000001b3L;
        }
        return h;
    }
}
