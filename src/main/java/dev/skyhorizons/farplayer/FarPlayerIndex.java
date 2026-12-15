package dev.skyhorizons.farplayer;


import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.component.DataComponents;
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

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.LongPredicate;
import java.util.function.ToIntFunction;

// O(P) region-thread-safe spatial index and shared packet cache for online far-player targets.
// Uses copy-on-write immutable Long2ObjectOpenHashMap<TargetState[]> per world: 100% wait-free reads,
// zero secondary ConcurrentHashMap lookups, and zero-allocation top-K spatial queries.
public final class FarPlayerIndex {
    static final int CELL_SHIFT = 7; // 128x128 blocks (8x8 chunks) per spatial bucket
    static final ItemStack[] EMPTY_EQUIPMENT = new ItemStack[6];

    record Snapshot(
        UUID uuid,
        int replicaId,
        UUID worldUid,
        double x,
        double y,
        double z,
        long chunkPos,
        float yaw,
        float pitch,
        byte yawByte,
        byte pitchByte,
        byte headYawByte,
        boolean onGround,
        byte flags,
        byte livingFlags,
        Pose pose,
        byte skinParts,
        HumanoidArm mainHand,
        double scale,
        long metaHash,
        long equipHash,
        boolean hasEquipment,
        ClientboundSetEntityDataPacket metaPacket,
        ClientboundUpdateAttributesPacket scalePacket,
        ItemStack[] equipment,
        ClientboundRotateHeadPacket headPacket,
        TargetState owner
    ) {
        int swingSeq() { return owner.swingSeq; }
        long swingAtNanos() { return owner.swingAtNanos; }
        Packet<? super ClientGamePacketListener> swingPacket() { return owner.swingPacket; }
    }

    private static final class TargetState {
        final UUID uuid;
        final int replicaId;
        final long[] equipSlotHashes = new long[FarPlayerPackets.EQUIPMENT_SLOTS.length];
        final long[] scratchSlotHashes = new long[FarPlayerPackets.EQUIPMENT_SLOTS.length];
        volatile Snapshot snapshot;
        volatile UUID worldUid;
        volatile long cellKey;
        volatile boolean indexed;
        volatile int swingSeq;
        volatile int swingHand = -1;
        volatile long swingAtNanos;
        volatile Packet<? super ClientGamePacketListener> swingPacket;
        Packet<? super ClientGamePacketListener> mainSwingCache;
        Packet<? super ClientGamePacketListener> offSwingCache;

        TargetState(UUID uuid, int replicaId) {
            this.uuid = uuid;
            this.replicaId = replicaId;
        }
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
                for (TargetState existing : arr) {
                    if (existing == state) return;
                }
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
            int len = arr.length;
            for (int i = 0; i < len; i++) {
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

        boolean isEmpty() {
            return cells.isEmpty();
        }
    }

    private final ConcurrentHashMap<UUID, TargetState> targets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, WorldGrid> worldGrids = new ConcurrentHashMap<>();
    private final ToIntFunction<ServerLevel> entityIdAllocator;

    public FarPlayerIndex() {
        this.entityIdAllocator = FarPlayerPackets::nextEntityId;
    }

    // Package-private test constructor with custom entity ID allocator.
    public FarPlayerIndex(Function<World, Integer> entityIdAllocator) {
        this.entityIdAllocator = level -> entityIdAllocator.apply(level != null ? level.getWorld() : null);
    }

    static boolean isVanished(Player player) {
        if (!player.hasMetadata("vanished")) return false;
        for (var meta : player.getMetadata("vanished")) {
            if (meta.asBoolean()) return true;
        }
        return false;
    }

    public void update(ServerPlayer handle) {
        update(handle, true);
    }

    // Two-tier region-thread sampler:
    // - Fast path (every 5 ticks): pure primitive pos/rot/onGround + hot action flags/pose, deadband early-exit.
    // - Slow path (every slow-sample-ticks, default 40): vanished metadata, scale attribute, skinParts, mainHand, equipment.
    public void update(ServerPlayer handle, boolean sampleSlow) {
        UUID uuid = handle.getUUID();
        TargetState state = targets.get(uuid);
        if (!handle.isAlive() || handle.isRemoved() || handle.isSpectator()) {
            if (state != null) remove(uuid);
            return;
        }
        Snapshot prev = state != null ? state.snapshot : null;
        boolean doSlow = sampleSlow || prev == null;
        if (doSlow && isVanished(handle.getBukkitEntity())) {
            if (state != null) remove(uuid);
            return;
        }
        ServerLevel level = handle.level();
        UUID worldUid = level.uuid;
        if (state == null) {
            state = targets.computeIfAbsent(uuid,
                id -> new TargetState(id, entityIdAllocator.applyAsInt(level)));
            prev = state.snapshot;
        }

        double x = handle.getX(), y = handle.getY(), z = handle.getZ();
        float yaw = handle.getYRot(), pitch = handle.getXRot(), headYaw = handle.getYHeadRot();
        byte yawByte = Mth.packDegrees(yaw);
        byte pitchByte = Mth.packDegrees(pitch);
        byte headYawByte = Mth.packDegrees(headYaw);
        boolean onGround = handle.onGround();

        byte flags = FarPlayerPackets.readSharedFlags(handle);
        byte livingFlags = FarPlayerPackets.readLivingFlags(handle);
        Pose pose = handle.getPose();

        byte skinParts;
        HumanoidArm mainHand;
        double scale;
        boolean hasEquip;
        long equipHash;
        if (doSlow) {
            skinParts = FarPlayerPackets.readSkinParts(handle);
            mainHand = handle.getMainArm();
            scale = FarPlayerPackets.readScale(handle);
            hasEquip = false;
            equipHash = 0xcbf29ce484222325L;
            for (int i = 0; i < FarPlayerPackets.EQUIPMENT_SLOTS.length; i++) {
                ItemStack raw = handle.getItemBySlot(FarPlayerPackets.EQUIPMENT_SLOTS[i]);
                if (raw != null && !raw.isEmpty()) hasEquip = true;
                long slotHash = mixEquipment(0xcbf29ce484222325L, raw);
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
        if (prev != null && state.indexed
            && prev.worldUid.equals(worldUid)
            && prev.onGround == onGround
            && prev.metaHash == metaHash
            && prev.equipHash == equipHash && prev.hasEquipment == hasEquip
            && Math.abs(scale - prev.scale) < FarPlayerTracker.SCALE_DEADBAND
            && FarPlayerTracker.angleDelta(yawByte, prev.yawByte) < FarPlayerTracker.ROT_DEADBAND
            && FarPlayerTracker.angleDelta(pitchByte, prev.pitchByte) < FarPlayerTracker.ROT_DEADBAND
            && FarPlayerTracker.angleDelta(headYawByte, prev.headYawByte) < FarPlayerTracker.ROT_DEADBAND) {
            double dx = x - prev.x, dy = y - prev.y, dz = z - prev.z;
            if (dx * dx + dy * dy + dz * dz < FarPlayerTracker.POS_DEADBAND_SQ) {
                return;
            }
        }

        ClientboundSetEntityDataPacket metaPacket = (prev != null && prev.metaHash == metaHash && prev.metaPacket != null)
            ? prev.metaPacket
            : FarPlayerPackets.entityData(state.replicaId, flags, livingFlags, pose, mainHand, skinParts);

        ClientboundUpdateAttributesPacket scalePacket;
        if (Math.abs(scale - 1.0) < FarPlayerTracker.SCALE_DEADBAND) {
            scalePacket = null;
        } else if (prev != null && prev.scalePacket != null && Math.abs(prev.scale - scale) < FarPlayerTracker.SCALE_DEADBAND) {
            scalePacket = prev.scalePacket;
        } else {
            scalePacket = FarPlayerPackets.scaleAttribute(state.replicaId, scale);
        }

        ItemStack[] equipment;
        if (prev != null && prev.equipHash == equipHash && prev.hasEquipment == hasEquip) {
            equipment = prev.equipment;
        } else if (hasEquip) {
            ItemStack[] prevSlots = prev != null ? prev.equipment : null;
            ItemStack[] nextSlots = new ItemStack[FarPlayerPackets.EQUIPMENT_SLOTS.length];
            for (int i = 0; i < FarPlayerPackets.EQUIPMENT_SLOTS.length; i++) {
                long slotHash = state.scratchSlotHashes[i];
                if (prevSlots != null && state.equipSlotHashes[i] == slotHash) {
                    nextSlots[i] = prevSlots[i];
                } else {
                    state.equipSlotHashes[i] = slotHash;
                    ItemStack raw = handle.getItemBySlot(FarPlayerPackets.EQUIPMENT_SLOTS[i]);
                    nextSlots[i] = (raw == null || raw.isEmpty()) ? null : FarPlayerPackets.stripVisual(raw);
                }
            }
            equipment = nextSlots;
        } else {
            Arrays.fill(state.equipSlotHashes, 0L);
            equipment = EMPTY_EQUIPMENT;
        }

        ClientboundRotateHeadPacket headPacket;
        if (prev != null && prev.headPacket != null
            && FarPlayerTracker.angleDelta(headYawByte, prev.headYawByte) < FarPlayerTracker.ROT_DEADBAND) {
            headYawByte = prev.headYawByte;
            headPacket = prev.headPacket;
        } else {
            headPacket = FarPlayerPackets.rotateHead(state.replicaId, headYawByte);
        }

        int chunkX = Mth.floor(x) >> 4;
        int chunkZ = Mth.floor(z) >> 4;
        Snapshot next = new Snapshot(
            uuid, state.replicaId, worldUid,
            x, y, z, chunkKey(chunkX, chunkZ), yaw, pitch, yawByte, pitchByte, headYawByte, onGround,
            flags, livingFlags, pose, skinParts, mainHand, scale, metaHash, equipHash, hasEquip,
            metaPacket, scalePacket, equipment, headPacket, state
        );
        state.snapshot = next;
        updateCell(state, worldUid, chunkKey(chunkX >> 3, chunkZ >> 3));
    }

    // Lock-free, zero-allocation (after first swing per hand) Netty-thread swing recorder.
    public void recordSwing(UUID uuid, boolean offHand) {
        if (uuid == null) return;
        TargetState state = targets.get(uuid);
        if (state == null) return;
        recordSwingState(state, offHand, System.nanoTime());
    }

    void recordSwing(UUID uuid, boolean offHand, long nowNanos) {
        if (uuid == null) return;
        TargetState state = targets.get(uuid);
        if (state == null) return;
        recordSwingState(state, offHand, nowNanos);
    }

    private static void recordSwingState(TargetState state, boolean offHand, long nowNanos) {
        int hand = offHand ? 1 : 0;
        if (state.swingHand == hand && nowNanos - state.swingAtNanos < 50_000_000L) return;
        Packet<? super ClientGamePacketListener> packet;
        if (offHand) {
            packet = state.offSwingCache;
            if (packet == null) packet = state.offSwingCache = FarPlayerPackets.swingPacket(state.replicaId, true);
        } else {
            packet = state.mainSwingCache;
            if (packet == null) packet = state.mainSwingCache = FarPlayerPackets.swingPacket(state.replicaId, false);
        }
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

    // Package-private test helper to inject synthetic snapshots without a live ServerPlayer.
    Snapshot putSynthetic(UUID uuid, UUID worldUid, double x, double y, double z,
                          float yaw, float pitch, float headYaw, boolean onGround,
                          long metaHash, long equipHash, boolean hasEquipment) {
        return putSynthetic(uuid, worldUid, x, y, z, yaw, pitch, headYaw, onGround, 1.0, metaHash, equipHash, hasEquipment);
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
        byte yawByte = Mth.packDegrees(yaw);
        byte pitchByte = Mth.packDegrees(pitch);
        byte headYawByte = Mth.packDegrees(headYaw);
        Snapshot prev = state.snapshot;
        ClientboundRotateHeadPacket headPacket = (prev != null && prev.headYawByte == headYawByte && prev.headPacket != null)
            ? prev.headPacket
            : FarPlayerPackets.rotateHead(state.replicaId, headYawByte);
        ClientboundUpdateAttributesPacket scalePacket = Math.abs(scale - 1.0) < FarPlayerTracker.SCALE_DEADBAND
            ? null
            : FarPlayerPackets.scaleAttribute(state.replicaId, scale);
        ClientboundSetEntityDataPacket metaPacket = (prev != null && prev.metaHash == metaHash && prev.metaPacket != null)
            ? prev.metaPacket
            : FarPlayerPackets.entityData(state.replicaId, flags, livingFlags, pose, mainHand, skinParts);
        int chunkX = Mth.floor(x) >> 4;
        int chunkZ = Mth.floor(z) >> 4;
        Snapshot next = new Snapshot(
            uuid, state.replicaId, worldUid,
            x, y, z, chunkKey(chunkX, chunkZ), yaw, pitch, yawByte, pitchByte, headYawByte, onGround,
            flags, livingFlags, pose, skinParts, mainHand, scale, metaHash, equipHash, hasEquipment,
            metaPacket, scalePacket, equipment != null ? equipment : EMPTY_EQUIPMENT, headPacket, state
        );
        state.snapshot = next;
        updateCell(state, worldUid, chunkKey(chunkX >> 3, chunkZ >> 3));
        return next;
    }

    public void remove(UUID uuid) {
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
        targets.values().removeIf(state -> {
            Snapshot snap = state.snapshot;
            return snap != null && worldUid.equals(snap.worldUid);
        });
    }

    public void clear() {
        targets.clear();
        worldGrids.clear();
    }

    public int size() {
        return targets.size();
    }

    // Zero-allocation top-K spatial query writing sorted nearest snapshots and squared distances
    // directly into caller-owned scratch arrays.
    int nearestInto(UUID worldUid, UUID viewerUuid, double vx, double vz,
                    double maxDistance, int limit, Predicate<UUID> eligible,
                    Snapshot[] outSnaps, double[] outDistSq) {
        return nearestInto(worldUid, viewerUuid, vx, vz,
            FarPlayerTracker.MIN_FAR_DIST * FarPlayerTracker.MIN_FAR_DIST,
            maxDistance, limit, eligible, outSnaps, outDistSq);
    }

    int nearestInto(UUID worldUid, UUID viewerUuid, double vx, double vz,
                    double minDistSq, double maxDistance, int limit, Predicate<UUID> eligible,
                    Snapshot[] outSnaps, double[] outDistSq) {
        return nearestInto(worldUid, viewerUuid, vx, vz, minDistSq, maxDistance, maxDistance, limit,
            eligible, null, null, outSnaps, outDistSq);
    }

    int nearestInto(UUID worldUid, UUID viewerUuid, double vx, double vz,
                    double minDistSq, double enterMaxDistance, double exitMaxDistance, int limit,
                    Predicate<UUID> eligible, Predicate<UUID> active, LongPredicate chunkLoaded,
                    Snapshot[] outSnaps, double[] outDistSq) {
        if (limit <= 0 || enterMaxDistance <= 0.0 || worldUid == null) return 0;
        WorldGrid grid = worldGrids.get(worldUid);
        if (grid == null) return 0;

        int cap = Math.min(limit, Math.min(outSnaps.length, outDistSq.length));
        if (cap <= 0) return 0;

        double queryMaxDistance = Math.max(enterMaxDistance, exitMaxDistance);
        double enterMaxDistSq = enterMaxDistance * enterMaxDistance;
        double exitMaxDistSq = queryMaxDistance * queryMaxDistance;
        int minCx = Mth.floor(vx - queryMaxDistance) >> CELL_SHIFT;
        int maxCx = Mth.floor(vx + queryMaxDistance) >> CELL_SHIFT;
        int minCz = Mth.floor(vz - queryMaxDistance) >> CELL_SHIFT;
        int maxCz = Mth.floor(vz + queryMaxDistance) >> CELL_SHIFT;

        var cells = grid.cells;
        if (cells.isEmpty()) return 0;
        int count = 0;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                TargetState[] bucket = cells.get(chunkKey(cx, cz));
                if (bucket == null) continue;
                for (int i = 0, len = bucket.length; i < len; i++) {
                    TargetState state = bucket[i];
                    UUID targetId = state.uuid;
                    if (targetId.equals(viewerUuid)) continue;
                    Snapshot snap = state.snapshot;
                    if (snap == null || !worldUid.equals(snap.worldUid)) continue;
                    double dx = snap.x - vx;
                    double dz = snap.z - vz;
                    double distSq = dx * dx + dz * dz;
                    if (distSq < minDistSq || distSq > exitMaxDistSq) continue;
                    if (count == cap && distSq >= outDistSq[cap - 1]) continue;
                    if (distSq > enterMaxDistSq && (active == null || !active.test(targetId))) continue;
                    if (!eligible.test(targetId)) continue;
                    if (chunkLoaded != null && !chunkLoaded.test(snap.chunkPos)) continue;
                    // In-place insertion into ascending top-K array (K is small, typically <= 32).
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
            if (state.indexed && state.worldUid != null) {
                removeFromCell(state.worldUid, state.cellKey, state);
            }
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
        h = (h ^ (mainHand == null ? 0 : mainHand.ordinal())) * 0x100000001b3L;
        return h;
    }

    private static long mixEquipment(long h, ItemStack stack) {
        if (stack == null || stack.isEmpty()) return (h ^ 0x517cc1b727220a95L) * 0x100000001b3L;
        h = (h ^ System.identityHashCode(stack.getItem())) * 0x100000001b3L;
        h = (h ^ (stack.hasFoil() ? 1L : 0L)) * 0x100000001b3L;
        var dye = stack.get(DataComponents.DYED_COLOR);
        if (dye != null) h = (h ^ dye.hashCode()) * 0x100000001b3L;
        var trim = stack.get(DataComponents.TRIM);
        if (trim != null) h = (h ^ trim.hashCode()) * 0x100000001b3L;
        var cmd = stack.get(DataComponents.CUSTOM_MODEL_DATA);
        if (cmd != null) h = (h ^ cmd.hashCode()) * 0x100000001b3L;
        var model = stack.get(DataComponents.ITEM_MODEL);
        if (model != null) h = (h ^ model.hashCode()) * 0x100000001b3L;
        var equippable = stack.get(DataComponents.EQUIPPABLE);
        if (equippable != null) h = (h ^ equippable.hashCode()) * 0x100000001b3L;
        var profile = stack.get(DataComponents.PROFILE);
        if (profile != null) h = (h ^ profile.hashCode()) * 0x100000001b3L;
        var banner = stack.get(DataComponents.BANNER_PATTERNS);
        if (banner != null) h = (h ^ banner.hashCode()) * 0x100000001b3L;
        var baseColor = stack.get(DataComponents.BASE_COLOR);
        if (baseColor != null) h = (h ^ baseColor.ordinal()) * 0x100000001b3L;
        return h;
    }

    private static long chunkKey(int x, int z) { return (x & 0xffffffffL) | ((long) z << 32); }
}
