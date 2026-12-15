package dev.skyhorizons.farplayer;


import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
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
import java.util.concurrent.locks.StampedLock;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

// O(P) region-thread-safe spatial index and shared packet cache for online far-player targets.
// Uses per-world primitive Long2ObjectOpenHashMap<TargetState[]> under StampedLock: zero Long boxing,
// zero secondary ConcurrentHashMap lookups, and zero-allocation top-K spatial queries.
public final class FarPlayerIndex {
    static final int CELL_SHIFT = 7; // 128x128 blocks (8x8 chunks) per spatial bucket

    record Snapshot(
        UUID uuid,
        int replicaId,
        UUID worldUid,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        byte yawByte,
        byte pitchByte,
        byte headYawByte,
        boolean onGround,
        double scale,
        long metaHash,
        long equipHash,
        boolean hasEquipment,
        ClientboundSetEntityDataPacket metaPacket,
        ClientboundUpdateAttributesPacket scalePacket,
        ClientboundSetEquipmentPacket equipPacket,
        ClientboundRotateHeadPacket headPacket
    ) {}

    private static final class TargetState {
        final UUID uuid;
        final int replicaId;
        volatile Snapshot snapshot;
        UUID worldUid;
        long cellKey;
        boolean indexed;

        TargetState(UUID uuid, int replicaId) {
            this.uuid = uuid;
            this.replicaId = replicaId;
        }
    }

    private static final class WorldGrid {
        final StampedLock lock = new StampedLock();
        final Long2ObjectOpenHashMap<TargetState[]> cells = new Long2ObjectOpenHashMap<>(64);

        void add(long cellKey, TargetState state) {
            long stamp = lock.writeLock();
            try {
                TargetState[] arr = cells.get(cellKey);
                if (arr == null) {
                    cells.put(cellKey, new TargetState[]{state});
                    return;
                }
                for (TargetState existing : arr) {
                    if (existing == state) return;
                }
                TargetState[] next = Arrays.copyOf(arr, arr.length + 1);
                next[arr.length] = state;
                cells.put(cellKey, next);
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        public void remove(long cellKey, TargetState state) {
            long stamp = lock.writeLock();
            try {
                TargetState[] arr = cells.get(cellKey);
                if (arr == null) return;
                int len = arr.length;
                for (int i = 0; i < len; i++) {
                    if (arr[i] == state) {
                        if (len == 1) {
                            cells.remove(cellKey);
                        } else {
                            TargetState[] next = new TargetState[len - 1];
                            if (i > 0) System.arraycopy(arr, 0, next, 0, i);
                            if (i < len - 1) System.arraycopy(arr, i + 1, next, i, len - 1 - i);
                            cells.put(cellKey, next);
                        }
                        return;
                    }
                }
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        boolean isEmpty() {
            long stamp = lock.readLock();
            try {
                return cells.isEmpty();
            } finally {
                lock.unlockRead(stamp);
            }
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

    static long cellKey(double x, double z) {
        int cx = Mth.floor(x) >> CELL_SHIFT;
        int cz = Mth.floor(z) >> CELL_SHIFT;
        return chunkKey(cx, cz);
    }

    static boolean isVanished(Player player) {
        if (!player.hasMetadata("vanished")) return false;
        for (var meta : player.getMetadata("vanished")) {
            if (meta.asBoolean()) return true;
        }
        return false;
    }

    public void update(ServerPlayer handle) {
        UUID uuid = handle.getUUID();
        if (!handle.isAlive() || handle.isRemoved() || handle.isSpectator() || isVanished(handle.getBukkitEntity())) {
            remove(uuid);
            return;
        }
        ServerLevel level = handle.level();
        UUID worldUid = level.uuid;
        TargetState state = targets.computeIfAbsent(uuid,
            id -> new TargetState(id, entityIdAllocator.applyAsInt(level)));

        double x = handle.getX(), y = handle.getY(), z = handle.getZ();
        float yaw = handle.getYRot(), pitch = handle.getXRot(), headYaw = handle.getYHeadRot();
        byte yawByte = Mth.packDegrees(yaw);
        byte pitchByte = Mth.packDegrees(pitch);
        byte headYawByte = Mth.packDegrees(headYaw);
        boolean onGround = handle.onGround();

        byte flags = FarPlayerPackets.readSharedFlags(handle);
        byte livingFlags = FarPlayerPackets.readLivingFlags(handle);
        byte skinParts = FarPlayerPackets.readSkinParts(handle);
        Pose pose = handle.getPose();
        HumanoidArm mainHand = handle.getMainArm();
        double scale = FarPlayerPackets.readScale(handle);
        long metaHash = hashMeta(flags, livingFlags, skinParts, pose, mainHand);

        boolean hasEquip = false;
        long equipHash = 0xcbf29ce484222325L;
        for (int i = 0; i < FarPlayerPackets.EQUIPMENT_SLOTS.length; i++) {
            ItemStack raw = handle.getItemBySlot(FarPlayerPackets.EQUIPMENT_SLOTS[i]);
            if (raw != null && !raw.isEmpty()) hasEquip = true;
            equipHash = mixEquipment(equipHash, raw);
        }

        Snapshot prev = state.snapshot;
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

        ClientboundSetEquipmentPacket equipPacket;
        if (prev != null && prev.equipHash == equipHash && prev.hasEquipment == hasEquip) {
            equipPacket = prev.equipPacket;
        } else if (hasEquip) {
            ItemStack[] stripped = new ItemStack[FarPlayerPackets.EQUIPMENT_SLOTS.length];
            for (int i = 0; i < FarPlayerPackets.EQUIPMENT_SLOTS.length; i++) {
                stripped[i] = FarPlayerPackets.stripVisual(handle.getItemBySlot(FarPlayerPackets.EQUIPMENT_SLOTS[i]));
            }
            equipPacket = FarPlayerPackets.equipment(state.replicaId, stripped);
        } else {
            equipPacket = null;
        }

        ClientboundRotateHeadPacket headPacket;
        if (prev != null && prev.headPacket != null
            && FarPlayerTracker.angleDelta(headYawByte, prev.headYawByte) < FarPlayerTracker.ROT_DEADBAND) {
            headYawByte = prev.headYawByte;
            headPacket = prev.headPacket;
        } else {
            headPacket = FarPlayerPackets.rotateHead(state.replicaId, headYawByte);
        }

        Snapshot next = new Snapshot(
            uuid, state.replicaId, worldUid,
            x, y, z, yaw, pitch, yawByte, pitchByte, headYawByte, onGround,
            scale, metaHash, equipHash, hasEquip, metaPacket, scalePacket, equipPacket, headPacket
        );
        state.snapshot = next;
        updateCell(state, worldUid, cellKey(x, z));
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
        Snapshot next = new Snapshot(
            uuid, state.replicaId, worldUid,
            x, y, z, yaw, pitch, yawByte, pitchByte, headYawByte, onGround,
            scale, metaHash, equipHash, hasEquipment,
            prev != null && prev.metaHash == metaHash ? prev.metaPacket : null,
            scalePacket,
            prev != null && prev.equipHash == equipHash ? prev.equipPacket : null,
            headPacket
        );
        state.snapshot = next;
        updateCell(state, worldUid, cellKey(x, z));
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
        if (limit <= 0 || maxDistance <= 0.0 || worldUid == null) return 0;
        WorldGrid grid = worldGrids.get(worldUid);
        if (grid == null) return 0;

        int cap = Math.min(limit, Math.min(outSnaps.length, outDistSq.length));
        if (cap <= 0) return 0;

        double maxDistSq = maxDistance * maxDistance;
        int minCx = Mth.floor(vx - maxDistance) >> CELL_SHIFT;
        int maxCx = Mth.floor(vx + maxDistance) >> CELL_SHIFT;
        int minCz = Mth.floor(vz - maxDistance) >> CELL_SHIFT;
        int maxCz = Mth.floor(vz + maxDistance) >> CELL_SHIFT;

        int count = 0;
        long stamp = grid.lock.readLock();
        try {
            var cells = grid.cells;
            if (cells.isEmpty()) return 0;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    TargetState[] bucket = cells.get(chunkKey(cx, cz));
                    if (bucket == null) continue;
                    for (int i = 0, len = bucket.length; i < len; i++) {
                        TargetState state = bucket[i];
                        UUID targetId = state.uuid;
                        if (targetId.equals(viewerUuid) || !eligible.test(targetId)) continue;
                        Snapshot snap = state.snapshot;
                        if (snap == null || !worldUid.equals(snap.worldUid)) continue;
                        double dx = snap.x - vx;
                        double dz = snap.z - vz;
                        double distSq = dx * dx + dz * dz;
                        if (distSq < minDistSq || distSq > maxDistSq) continue;
                        if (count == cap && distSq >= outDistSq[cap - 1]) continue;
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
        } finally {
            grid.lock.unlockRead(stamp);
        }
        return count;
    }

    List<Snapshot> nearest(UUID worldUid, UUID viewerUuid, double vx, double vz,
                           double maxDistance, int limit, Predicate<UUID> eligible) {
        if (limit <= 0 || maxDistance <= 0.0 || worldUid == null) return List.of();
        Snapshot[] snaps = new Snapshot[limit];
        double[] dists = new double[limit];
        int count = nearestInto(worldUid, viewerUuid, vx, vz, maxDistance, limit, eligible, snaps, dists);
        if (count == 0) return List.of();
        List<Snapshot> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) result.add(snaps[i]);
        return result;
    }

    private void updateCell(TargetState state, UUID worldUid, long cellKey) {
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
