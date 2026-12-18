package dev.skyhorizons.nms;

import com.mojang.datafixers.util.Pair;
import dev.skyhorizons.core.ScratchPool;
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
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;

import static java.lang.invoke.MethodType.methodType;

/** Version-independent static helpers for far-player entity metadata, equipment, and visual hashing. */
public final class EntityPacketHelper {
    public static final EquipmentSlot[] EQUIPMENT_SLOTS = {
        EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
        EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    private static final ScratchPool<FriendlyByteBuf> SCRATCH_BUF =
        ScratchPool.of(() -> new FriendlyByteBuf(Unpooled.buffer(8)), FriendlyByteBuf::release);

    private static final MethodHandle ATTRIBUTES_SNAPSHOT_CTOR = ReflectionKit.findPrivateConstructor(
        ClientboundUpdateAttributesPacket.class, methodType(void.class, int.class, List.class));
    private static final MethodHandle ROTATE_HEAD_CTOR = ReflectionKit.findPrivateConstructor(
        ClientboundRotateHeadPacket.class, methodType(void.class, int.class, byte.class));

    /** Lazy holder so loading EntityPacketHelper in unbootstrapped unit tests does not trigger Entity.<clinit>. */
    private static final class Accessors {
        static final EntityDataAccessor<Byte> DATA_SHARED_FLAGS = findAccessor(Entity.class, "DATA_SHARED_FLAGS_ID");
        static final EntityDataAccessor<Pose> DATA_POSE = findAccessor(Entity.class, "DATA_POSE");
        static final EntityDataAccessor<Byte> DATA_LIVING_FLAGS = findAccessor(LivingEntity.class, "DATA_LIVING_ENTITY_FLAGS");
        static final EntityDataAccessor<HumanoidArm> DATA_MAIN_HAND = findAccessor(Avatar.class, "DATA_PLAYER_MAIN_HAND");
        static final EntityDataAccessor<Byte> DATA_SKIN_PARTS = findAccessor(Avatar.class, "DATA_PLAYER_MODE_CUSTOMISATION");
        static final DataComponentType<?>[] VISUAL_COMPONENTS = {
            DataComponents.DYED_COLOR, DataComponents.TRIM, DataComponents.CUSTOM_MODEL_DATA,
            DataComponents.ITEM_MODEL, DataComponents.EQUIPPABLE, DataComponents.PROFILE,
            DataComponents.BANNER_PATTERNS, DataComponents.BASE_COLOR
        };
    }

    private EntityPacketHelper() {}

    @SuppressWarnings("unchecked")
    private static <T> EntityDataAccessor<T> findAccessor(Class<?> owner, String field) {
        return (EntityDataAccessor<T>) ReflectionKit.readStaticField(owner, field);
    }

    public static ClientboundSetEntityDataPacket entityData(
        int replicaId, byte flags, byte livingFlags, Pose pose, HumanoidArm mainHand, byte skinParts
    ) {
        List<SynchedEntityData.DataValue<?>> values = new ArrayList<>(5);
        if (Accessors.DATA_SHARED_FLAGS != null) values.add(SynchedEntityData.DataValue.create(Accessors.DATA_SHARED_FLAGS, flags));
        if (Accessors.DATA_LIVING_FLAGS != null) values.add(SynchedEntityData.DataValue.create(Accessors.DATA_LIVING_FLAGS, livingFlags));
        if (Accessors.DATA_POSE != null && pose != null) values.add(SynchedEntityData.DataValue.create(Accessors.DATA_POSE, pose));
        if (Accessors.DATA_MAIN_HAND != null && mainHand != null) values.add(SynchedEntityData.DataValue.create(Accessors.DATA_MAIN_HAND, mainHand));
        if (Accessors.DATA_SKIN_PARTS != null) values.add(SynchedEntityData.DataValue.create(Accessors.DATA_SKIN_PARTS, skinParts));
        return values.isEmpty() ? null : new ClientboundSetEntityDataPacket(replicaId, values);
    }

    public static ClientboundSetEntityDataPacket entityDataDiff(
        int replicaId,
        byte prevFlags, byte prevLivingFlags, Pose prevPose, HumanoidArm prevMainHand, byte prevSkinParts,
        byte flags, byte livingFlags, Pose pose, HumanoidArm mainHand, byte skinParts
    ) {
        List<SynchedEntityData.DataValue<?>> values = null;
        if (Accessors.DATA_SHARED_FLAGS != null && flags != prevFlags) {
            values = new ArrayList<>(4);
            values.add(SynchedEntityData.DataValue.create(Accessors.DATA_SHARED_FLAGS, flags));
        }
        if (Accessors.DATA_LIVING_FLAGS != null && livingFlags != prevLivingFlags) {
            if (values == null) values = new ArrayList<>(4);
            values.add(SynchedEntityData.DataValue.create(Accessors.DATA_LIVING_FLAGS, livingFlags));
        }
        if (Accessors.DATA_POSE != null && pose != null && pose != prevPose) {
            if (values == null) values = new ArrayList<>(3);
            values.add(SynchedEntityData.DataValue.create(Accessors.DATA_POSE, pose));
        }
        if (Accessors.DATA_MAIN_HAND != null && mainHand != null && mainHand != prevMainHand) {
            if (values == null) values = new ArrayList<>(2);
            values.add(SynchedEntityData.DataValue.create(Accessors.DATA_MAIN_HAND, mainHand));
        }
        if (Accessors.DATA_SKIN_PARTS != null && skinParts != prevSkinParts) {
            if (values == null) values = new ArrayList<>(1);
            values.add(SynchedEntityData.DataValue.create(Accessors.DATA_SKIN_PARTS, skinParts));
        }
        return values == null ? null : new ClientboundSetEntityDataPacket(replicaId, values);
    }

    public static ClientboundUpdateAttributesPacket scaleAttribute(int replicaId, double scale) {
        if (ATTRIBUTES_SNAPSHOT_CTOR != null) {
            try {
                List<ClientboundUpdateAttributesPacket.AttributeSnapshot> list = List.of(
                    new ClientboundUpdateAttributesPacket.AttributeSnapshot(Attributes.SCALE, scale, List.of()));
                return (ClientboundUpdateAttributesPacket) ATTRIBUTES_SNAPSHOT_CTOR.invokeExact(replicaId, list);
            } catch (Error e) {
                throw e;
            } catch (Throwable ignored) {}
        }
        var instance = new AttributeInstance(Attributes.SCALE, ignored -> {});
        instance.setBaseValue(scale);
        return new ClientboundUpdateAttributesPacket(replicaId, List.of(instance));
    }

    public static ClientboundAnimatePacket decodeAnimateSwing(int replicaId, boolean offHand) {
        FriendlyByteBuf buf = SCRATCH_BUF.get();
        buf.clear();
        buf.writeVarInt(replicaId);
        buf.writeByte(offHand ? 3 : 0);
        return ClientboundAnimatePacket.STREAM_CODEC.decode(buf);
    }

    public static ClientboundRotateHeadPacket rotateHead(int replicaId, byte headYawByte) {
        if (ROTATE_HEAD_CTOR != null) {
            try {
                return (ClientboundRotateHeadPacket) ROTATE_HEAD_CTOR.invokeExact(replicaId, headYawByte);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable ignored) {}
        }
        FriendlyByteBuf buf = SCRATCH_BUF.get();
        buf.clear();
        buf.writeVarInt(replicaId);
        buf.writeByte(headYawByte);
        return ClientboundRotateHeadPacket.STREAM_CODEC.decode(buf);
    }

    public static ClientboundMoveEntityPacket.Rot moveRot(int replicaId, byte yawByte, byte pitchByte, boolean onGround) {
        return new ClientboundMoveEntityPacket.Rot(replicaId, yawByte, pitchByte, onGround);
    }

    public static ClientboundRemoveEntitiesPacket removeEntities(int replicaId) {
        return new ClientboundRemoveEntitiesPacket(replicaId);
    }

    public static ClientboundRemoveEntitiesPacket removeEntities(IntList replicaIds) {
        return new ClientboundRemoveEntitiesPacket(replicaIds);
    }

    public static ClientboundBundlePacket bundle(List<Packet<? super ClientGamePacketListener>> packets) {
        return new ClientboundBundlePacket(packets);
    }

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

    public static byte readSharedFlags(Entity e) { return Accessors.DATA_SHARED_FLAGS != null ? e.getEntityData().get(Accessors.DATA_SHARED_FLAGS) : 0; }
    public static byte readLivingFlags(LivingEntity e) { return Accessors.DATA_LIVING_FLAGS != null ? e.getEntityData().get(Accessors.DATA_LIVING_FLAGS) : 0; }
    public static byte readSkinParts(Avatar a) { return Accessors.DATA_SKIN_PARTS != null ? a.getEntityData().get(Accessors.DATA_SKIN_PARTS) : 0x7F; }
    public static double readScale(LivingEntity e) { return e.getAttributeValue(Attributes.SCALE); }

    public static ItemStack stripVisualItem(ItemStack source) {
        if (source == null || source.isEmpty()) return ItemStack.EMPTY;
        ItemStack copy = new ItemStack(source.getItem(), 1);
        for (DataComponentType<?> type : Accessors.VISUAL_COMPONENTS) copyComponent(source, copy, type);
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
        for (DataComponentType<?> type : Accessors.VISUAL_COMPONENTS) {
            Object v = stack.get(type);
            if (v != null) h = (h ^ v.hashCode()) * 0x100000001b3L;
        }
        return h;
    }
}
