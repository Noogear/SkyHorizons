package dev.skyhorizons.farplayer;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.nms.EntityPacketHelper;
import dev.skyhorizons.nms.NmsBridge;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * O(P) region-thread-safe spatial index and shared packet cache for online far-player targets.
 */
public final class FarPlayerIndex {
    static final int CELL_SHIFT = 7; // 128x128 blocks (8x8 chunks)
    static final ItemStack[] EMPTY_EQUIPMENT = new ItemStack[6];

    public record Snapshot(
        UUID uuid, int replicaId, UUID worldUid,
        double x, double y, double z, long chunkPos,
        float yaw, float pitch, byte yawByte, byte pitchByte, byte headYawByte, boolean onGround,
        byte flags, byte livingFlags, Pose pose, byte skinParts, HumanoidArm mainHand,
        double scale, long metaHash, long equipHash, boolean hasEquipment,
        ClientboundSetEntityDataPacket metaPacket, ClientboundUpdateAttributesPacket scalePacket,
        ItemStack[] equipment, ClientboundRotateHeadPacket headPacket, TargetState owner
    ) {
        int swingSeq() { return owner.swingSeq; }
        long swingAtNanos() { return owner.swingAtNanos; }
        Packet<? super ClientGamePacketListener> swingPacket() { return owner.swingPacket; }
    }

    static final class TargetState {
        final UUID uuid;
        final int replicaId;
        final long[] equipSlotHashes = new long[EntityPacketHelper.EQUIPMENT_SLOTS.length];
        final long[] scratchSlotHashes = new long[EntityPacketHelper.EQUIPMENT_SLOTS.length];
        volatile Snapshot snapshot;
        volatile UUID worldUid;
        volatile long cellKey;
        volatile boolean indexed;
        volatile int swingSeq, swingHand = -1;
        volatile long swingAtNanos;
        volatile Packet<? super ClientGamePacketListener> swingPacket;
        Packet<? super ClientGamePacketListener> mainSwingCache, offSwingCache;

        TargetState(UUID uuid, int replicaId) { this.uuid = uuid; this.replicaId = replicaId; }
    }

    private static final class WorldGrid {
        private static final Long2ObjectOpenHashMap<TargetState[]> EMPTY = new Long2ObjectOpenHashMap<>(0);
        volatile Long2ObjectOpenHashMap<TargetState[]> cells = EMPTY;

        synchronized void add(long cellKey, TargetState state) {
            var cur = cells;
            TargetState[] arr = cur.get(cellKey);
            TargetState[] nextArr;
            if (arr == null) {
                nextArr = new TargetState[]{state};
            } else {
                for (TargetState existing : arr) if (existing == state) return;
                nextArr = Arrays.copyOf(arr, arr.length + 1);
                nextArr[arr.length] = state;
            }
            var nextMap = cur.isEmpty() ? new Long2ObjectOpenHashMap<TargetState[]>(16) : cur.clone();
            nextMap.put(cellKey, nextArr);
            cells = nextMap;
        }

        synchronized void remove(long cellKey, TargetState state) {
            var cur = cells;
            TargetState[] arr = cur.get(cellKey);
            if (arr == null) return;
            for (int i = 0, len = arr.length; i < len; i++) {
                if (arr[i] == state) {
                    var nextMap = cur.clone();
                    if (len == 1) {
                        nextMap.remove(cellKey);
                    } else {
                        TargetState[] nextArr = new TargetState[len - 1];
                        if (i > 0) System.arraycopy(arr, 0, nextArr, 0, i);
                        if (i < len - 1) System.arraycopy(arr, i + 1, nextArr, i, len - 1 - i);
                        nextMap.put(cellKey, nextArr);
                    }
                    cells = nextMap.isEmpty() ? EMPTY : nextMap;
                    return;
                }
            }
        }
    }

    private final ConcurrentHashMap<UUID, TargetState> targets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, WorldGrid> worldGrids = new ConcurrentHashMap<>();
    private final Set<UUID> vanishedCache = ConcurrentHashMap.newKeySet();
    private final ToIntFunction<ServerLevel> entityIdAllocator;

    public FarPlayerIndex() { this.entityIdAllocator = NmsBridge.INSTANCE::nextEntityId; }

    public FarPlayerIndex(Function<World, Integer> entityIdAllocator) {
        this.entityIdAllocator = level -> entityIdAllocator.apply(level != null ? level.getWorld() : null);
    }

    static boolean isVanished(Player player) {
        if (!player.hasMetadata("vanished")) return false;
        for (var meta : player.getMetadata("vanished")) if (meta.asBoolean()) return true;
        return false;
    }

    public void update(ServerPlayer handle) { update(handle, true); }

    public void update(ServerPlayer handle, boolean sampleSlow) {
        UUID uuid = handle.getUUID();
        TargetState state = targets.get(uuid);
        if (!handle.isAlive() || handle.isRemoved() || handle.isSpectator()) {
            if (state != null) remove(uuid);
            return;
        }
        Snapshot prev = state != null ? state.snapshot : null;
        if (!sampleSlow && prev == null && vanishedCache.contains(uuid)) {
            return;
        }
        boolean doSlow = sampleSlow || prev == null;
        if (doSlow) {
            if (isVanished(handle.getBukkitEntity())) {
                vanishedCache.add(uuid);
                if (state != null) removeTargetOnly(uuid);
                return;
            }
            vanishedCache.remove(uuid);
        }
        ServerLevel level = handle.level();
        UUID worldUid = level.uuid;
        if (state == null) {
            state = targets.computeIfAbsent(uuid, id -> new TargetState(id, entityIdAllocator.applyAsInt(level)));
            prev = state.snapshot;
        }

        double x = handle.getX(), y = handle.getY(), z = handle.getZ();
        float yaw = handle.getYRot(), pitch = handle.getXRot();
        byte yawByte = Mth.packDegrees(yaw), pitchByte = Mth.packDegrees(pitch), headYawByte = Mth.packDegrees(handle.getYHeadRot());
        boolean onGround = handle.onGround();
        byte flags = EntityPacketHelper.readSharedFlags(handle), livingFlags = EntityPacketHelper.readLivingFlags(handle);
        Pose pose = handle.getPose();

        byte skinParts;
        HumanoidArm mainHand;
        double scale;
        boolean hasEquip;
        long equipHash;
        if (doSlow) {
            skinParts = EntityPacketHelper.readSkinParts(handle);
            mainHand = handle.getMainArm();
            scale = EntityPacketHelper.readScale(handle);
            hasEquip = false;
            equipHash = 0xcbf29ce484222325L;
            for (int i = 0; i < EntityPacketHelper.EQUIPMENT_SLOTS.length; i++) {
                ItemStack raw = handle.getItemBySlot(EntityPacketHelper.EQUIPMENT_SLOTS[i]);
                if (raw != null && !raw.isEmpty()) hasEquip = true;
                long slotHash = EntityPacketHelper.hashVisualItem(0xcbf29ce484222325L, raw);
                state.scratchSlotHashes[i] = slotHash;
                equipHash = (equipHash ^ slotHash) * 0x100000001b3L;
            }
        } else {
            skinParts = prev.skinParts;
            mainHand = prev.mainHand;
            scale = prev.scale;
            hasEquip = prev.hasEquipment;
            equipHash = prev.equipHash;
        }

        long metaHash = hashMeta(flags, livingFlags, skinParts, pose, mainHand);
        if (prev != null && state.indexed && prev.worldUid.equals(worldUid) && prev.onGround == onGround
            && prev.metaHash == metaHash && prev.equipHash == equipHash && prev.hasEquipment == hasEquip
            && Math.abs(scale - prev.scale) < FarPlayerSession.SCALE_DEADBAND
            && FarPlayerSession.angleDelta(yawByte, prev.yawByte) < FarPlayerSession.ROT_DEADBAND
            && FarPlayerSession.angleDelta(pitchByte, prev.pitchByte) < FarPlayerSession.ROT_DEADBAND
            && FarPlayerSession.angleDelta(headYawByte, prev.headYawByte) < FarPlayerSession.ROT_DEADBAND) {
            double dx = x - prev.x, dy = y - prev.y, dz = z - prev.z;
            if (dx * dx + dy * dy + dz * dz < FarPlayerSession.POS_DEADBAND_SQ) return;
        }

        ClientboundSetEntityDataPacket metaPacket = (prev != null && prev.metaHash == metaHash && prev.metaPacket != null)
            ? prev.metaPacket : EntityPacketHelper.entityData(state.replicaId, flags, livingFlags, pose, mainHand, skinParts);
        ClientboundUpdateAttributesPacket scalePacket = Math.abs(scale - 1.0) < FarPlayerSession.SCALE_DEADBAND ? null
            : (prev != null && prev.scalePacket != null && Math.abs(prev.scale - scale) < FarPlayerSession.SCALE_DEADBAND)
                ? prev.scalePacket : EntityPacketHelper.scaleAttribute(state.replicaId, scale);

        ItemStack[] equipment;
        if (prev != null && prev.equipHash == equipHash && prev.hasEquipment == hasEquip) {
            equipment = prev.equipment;
        } else if (hasEquip) {
            ItemStack[] prevSlots = prev != null ? prev.equipment : null;
            ItemStack[] nextSlots = new ItemStack[EntityPacketHelper.EQUIPMENT_SLOTS.length];
            for (int i = 0; i < EntityPacketHelper.EQUIPMENT_SLOTS.length; i++) {
                long slotHash = state.scratchSlotHashes[i];
                if (prevSlots != null && state.equipSlotHashes[i] == slotHash) {
                    nextSlots[i] = prevSlots[i];
                } else {
                    state.equipSlotHashes[i] = slotHash;
                    ItemStack raw = handle.getItemBySlot(EntityPacketHelper.EQUIPMENT_SLOTS[i]);
                    nextSlots[i] = (raw == null || raw.isEmpty()) ? null : EntityPacketHelper.stripVisualItem(raw);
                }
            }
            equipment = nextSlots;
        } else {
            Arrays.fill(state.equipSlotHashes, 0L);
            equipment = EMPTY_EQUIPMENT;
        }

        ClientboundRotateHeadPacket headPacket;
        if (prev != null && prev.headPacket != null
            && FarPlayerSession.angleDelta(headYawByte, prev.headYawByte) < FarPlayerSession.ROT_DEADBAND) {
            headYawByte = prev.headYawByte;
            headPacket = prev.headPacket;
        } else {
            headPacket = EntityPacketHelper.rotateHead(state.replicaId, headYawByte);
        }

        int chunkX = Mth.floor(x) >> 4, chunkZ = Mth.floor(z) >> 4;
        state.snapshot = new Snapshot(
            uuid, state.replicaId, worldUid, x, y, z, ChunkKeys.pack(chunkX, chunkZ),
            yaw, pitch, yawByte, pitchByte, headYawByte, onGround,
            flags, livingFlags, pose, skinParts, mainHand, scale, metaHash, equipHash, hasEquip,
            metaPacket, scalePacket, equipment, headPacket, state);
        updateCell(state, worldUid, ChunkKeys.cellKeyFromChunk(chunkX, chunkZ));
    }

    public void recordSwing(UUID uuid, boolean offHand) { recordSwing(uuid, offHand, System.nanoTime()); }

    void recordSwing(UUID uuid, boolean offHand, long nowNanos) {
        TargetState state = uuid != null ? targets.get(uuid) : null;
        if (state == null) return;
        int hand = offHand ? 1 : 0;
        if (state.swingHand == hand && nowNanos - state.swingAtNanos < 50_000_000L) return;
        Packet<? super ClientGamePacketListener> packet = offHand
            ? (state.offSwingCache != null ? state.offSwingCache : (state.offSwingCache = NmsBridge.INSTANCE.swingPacket(state.replicaId, true)))
            : (state.mainSwingCache != null ? state.mainSwingCache : (state.mainSwingCache = NmsBridge.INSTANCE.swingPacket(state.replicaId, false)));
        state.swingHand = hand;
        state.swingAtNanos = nowNanos;
        state.swingPacket = packet;
        state.swingSeq = state.swingSeq + 1;
    }

    public boolean hasTargetsInWorld(UUID worldUid) {
        if (worldUid == null || targets.size() <= 1) return false;
        WorldGrid grid = worldGrids.get(worldUid);
        return grid != null && !grid.cells.isEmpty();
    }

    Snapshot putSynthetic(UUID uuid, UUID worldUid, double x, double y, double z,
                          float yaw, float pitch, float headYaw, boolean onGround,
                          double scale, long metaHash, long equipHash, boolean hasEquipment) {
        return putSynthetic(uuid, worldUid, x, y, z, yaw, pitch, headYaw, onGround,
            (byte) 0, (byte) 0, Pose.STANDING, (byte) 0x7f, HumanoidArm.RIGHT,
            scale, metaHash, equipHash, hasEquipment, EMPTY_EQUIPMENT);
    }

    Snapshot putSynthetic(UUID uuid, UUID worldUid, double x, double y, double z,
                          float yaw, float pitch, float headYaw, boolean onGround,
                          byte flags, byte livingFlags, Pose pose, byte skinParts, HumanoidArm mainHand,
                          double scale, long metaHash, long equipHash, boolean hasEquipment, ItemStack[] equipment) {
        TargetState state = targets.computeIfAbsent(uuid, id -> new TargetState(id, entityIdAllocator.applyAsInt(null)));
        byte yawByte = Mth.packDegrees(yaw), pitchByte = Mth.packDegrees(pitch), headYawByte = Mth.packDegrees(headYaw);
        Snapshot prev = state.snapshot;
        ClientboundRotateHeadPacket headPacket = (prev != null && prev.headYawByte == headYawByte && prev.headPacket != null)
            ? prev.headPacket : EntityPacketHelper.rotateHead(state.replicaId, headYawByte);
        ClientboundUpdateAttributesPacket scalePacket = Math.abs(scale - 1.0) < FarPlayerSession.SCALE_DEADBAND
            ? null : EntityPacketHelper.scaleAttribute(state.replicaId, scale);
        ClientboundSetEntityDataPacket metaPacket = (prev != null && prev.metaHash == metaHash && prev.metaPacket != null)
            ? prev.metaPacket : EntityPacketHelper.entityData(state.replicaId, flags, livingFlags, pose, mainHand, skinParts);
        int chunkX = Mth.floor(x) >> 4, chunkZ = Mth.floor(z) >> 4;
        Snapshot next = new Snapshot(
            uuid, state.replicaId, worldUid, x, y, z, ChunkKeys.pack(chunkX, chunkZ),
            yaw, pitch, yawByte, pitchByte, headYawByte, onGround,
            flags, livingFlags, pose, skinParts, mainHand, scale, metaHash, equipHash, hasEquipment,
            metaPacket, scalePacket, equipment != null ? equipment : EMPTY_EQUIPMENT, headPacket, state);
        state.snapshot = next;
        updateCell(state, worldUid, ChunkKeys.cellKeyFromChunk(chunkX, chunkZ));
        return next;
    }

    public void remove(UUID uuid) {
        vanishedCache.remove(uuid);
        removeTargetOnly(uuid);
    }

    private void removeTargetOnly(UUID uuid) {
        TargetState state = targets.remove(uuid);
        if (state == null) return;
        synchronized (state) {
            if (state.indexed && state.worldUid != null) {
                removeFromCell(state.worldUid, state.cellKey, state);
                state.indexed = false;
                state.worldUid = null;
            }
        }
    }

    public void clearWorld(UUID worldUid) {
        worldGrids.remove(worldUid);
        targets.values().removeIf(s -> s.snapshot != null && worldUid.equals(s.snapshot.worldUid));
    }

    public void clear() { targets.clear(); worldGrids.clear(); vanishedCache.clear(); }
    public int size() { return targets.size(); }

    int nearestInto(
        UUID worldUid, UUID viewerUuid, double vx, double vz,
        double minDistSq, double enterMaxDistance, double exitMaxDistance, int limit,
        Predicate<UUID> eligible, Predicate<UUID> active, LongPredicate chunkLoaded,
        Snapshot[] outSnaps, double[] outDistSq
    ) {
        if (limit <= 0 || enterMaxDistance <= 0.0 || worldUid == null) return 0;
        WorldGrid grid = worldGrids.get(worldUid);
        int cap = Math.min(limit, Math.min(outSnaps.length, outDistSq.length));
        if (grid == null || cap <= 0) return 0;
        var cells = grid.cells;
        if (cells.isEmpty()) return 0;

        double queryMax = Math.max(enterMaxDistance, exitMaxDistance);
        double enterMaxSq = enterMaxDistance * enterMaxDistance, exitMaxSq = queryMax * queryMax;
        int minCx = Mth.floor(vx - queryMax) >> CELL_SHIFT, maxCx = Mth.floor(vx + queryMax) >> CELL_SHIFT;
        int minCz = Mth.floor(vz - queryMax) >> CELL_SHIFT, maxCz = Mth.floor(vz + queryMax) >> CELL_SHIFT;

        int count = 0;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                TargetState[] bucket = cells.get(ChunkKeys.pack(cx, cz));
                if (bucket == null) continue;
                for (TargetState state : bucket) {
                    UUID targetId = state.uuid;
                    if (targetId.equals(viewerUuid)) continue;
                    Snapshot snap = state.snapshot;
                    if (snap == null || !worldUid.equals(snap.worldUid)) continue;
                    double dx = snap.x - vx, dz = snap.z - vz, distSq = dx * dx + dz * dz;
                    if (distSq < minDistSq || distSq > exitMaxSq) continue;
                    if (count == cap && distSq >= outDistSq[cap - 1]) continue;
                    if (distSq > enterMaxSq && (active == null || !active.test(targetId))) continue;
                    if (!eligible.test(targetId)) continue;
                    if (chunkLoaded != null && !chunkLoaded.test(snap.chunkPos)) continue;
                    int pos = count < cap ? count++ : cap - 1;
                    while (pos > 0 && distSq < outDistSq[pos - 1]) {
                        outDistSq[pos] = outDistSq[pos - 1];
                        outSnaps[pos] = outSnaps[pos - 1];
                        pos--;
                    }
                    outDistSq[pos] = distSq;
                    outSnaps[pos] = snap;
                }
            }
        }
        return count;
    }

    private void updateCell(TargetState state, UUID worldUid, long cellKey) {
        if (state.indexed && state.cellKey == cellKey && worldUid.equals(state.worldUid)) return;
        synchronized (state) {
            if (state.indexed && state.cellKey == cellKey && worldUid.equals(state.worldUid)) return;
            if (state.indexed && state.worldUid != null) removeFromCell(state.worldUid, state.cellKey, state);
            worldGrids.computeIfAbsent(worldUid, w -> new WorldGrid()).add(cellKey, state);
            state.worldUid = worldUid;
            state.cellKey = cellKey;
            state.indexed = true;
        }
    }

    private void removeFromCell(UUID worldUid, long cellKey, TargetState state) {
        WorldGrid grid = worldGrids.get(worldUid);
        if (grid != null) grid.remove(cellKey, state);
    }

    private static long hashMeta(byte flags, byte livingFlags, byte skinParts, Pose pose, HumanoidArm mainHand) {
        long h = 0xcbf29ce484222325L;
        h = (h ^ (flags & 0xFFL)) * 0x100000001b3L;
        h = (h ^ (livingFlags & 0xFFL)) * 0x100000001b3L;
        h = (h ^ (skinParts & 0xFFL)) * 0x100000001b3L;
        h = (h ^ (pose == null ? 0 : pose.ordinal())) * 0x100000001b3L;
        return (h ^ (mainHand == null ? 0 : mainHand.ordinal())) * 0x100000001b3L;
    }
}
