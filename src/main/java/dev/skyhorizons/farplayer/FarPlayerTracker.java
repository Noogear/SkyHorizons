package dev.skyhorizons.farplayer;

import dev.skyhorizons.Settings;

import io.netty.channel.ChannelHandlerContext;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongPredicate;
import java.util.function.Predicate;

// Per-viewer Netty-thread tracker for far-player replicas.
// Strict invariant: ClientboundRemoveEntitiesPacket is ONLY emitted for replica IDs that were
// previously spawned to this viewer and never on dimension changes or configuration resets.
public final class FarPlayerTracker {
    static final double MIN_FAR_DIST = 32.0; // Avoid 1-tick replica churn at spawn/teleport within native range
    public static final double DEFAULT_MIN_DIST_SQ = MIN_FAR_DIST * MIN_FAR_DIST;
    static final double TIER1_MAX_DIST = 200.0;
    static final double TIER2_MAX_DIST = 350.0;
    public static final int TIER1_TICKS = 5;  // 4 Hz (<= 200 blocks)
    static final int TIER2_TICKS = 10; // 2 Hz (200..350 blocks)
    static final int TIER3_TICKS = 20; // 1 Hz (> 350 blocks)
    static final double POS_DEADBAND_SQ = 0.25 * 0.25; // 0.25 blocks
    static final int ROT_DEADBAND = 4;                 // ~5.6 degrees in packed byte units
    static final double SCALE_DEADBAND = 0.01;         // Ignore tiny floating-point scale noise
    static final double EXIT_HYSTERESIS = 16.0;        // 1-chunk exit hysteresis at maxDistance boundary
    static final long SWING_MAX_AGE_NANOS = 400_000_000L;

    private static final class TrackedReplica {
        final UUID uuid;
        final int replicaId;
        final VecDeltaCodec posCodec = new VecDeltaCodec();
        double sentX, sentY, sentZ;
        byte sentYaw, sentPitch, sentHeadYaw;
        boolean sentOnGround;
        byte sentFlags, sentLivingFlags, sentSkinParts;
        Pose sentPose;
        HumanoidArm sentMainHand;
        double sentScale = 1.0;
        long sentMetaHash;
        long sentEquipHash;
        ItemStack[] sentEquipment;
        int sentSwingSeq;
        FarPlayerIndex.Snapshot lastSnap;
        long nextSyncTick;

        TrackedReplica(FarPlayerIndex.Snapshot snap, long nextSyncTick) {
            this.uuid = snap.uuid();
            this.replicaId = snap.replicaId();
            this.lastSnap = snap;
            this.posCodec.setBase(new Vec3(snap.x(), snap.y(), snap.z()));
            this.sentX = snap.x();
            this.sentY = snap.y();
            this.sentZ = snap.z();
            this.sentYaw = snap.yawByte();
            this.sentPitch = snap.pitchByte();
            this.sentHeadYaw = snap.headYawByte();
            this.sentOnGround = snap.onGround();
            this.sentFlags = snap.flags();
            this.sentLivingFlags = snap.livingFlags();
            this.sentPose = snap.pose();
            this.sentSkinParts = snap.skinParts();
            this.sentMainHand = snap.mainHand();
            this.sentMetaHash = snap.metaHash();
            this.sentSwingSeq = snap.swingSeq();
            this.nextSyncTick = nextSyncTick;
        }
    }

    private final ObjectOpenHashSet<UUID> knownProfiles = new ObjectOpenHashSet<>(32);
    private final ObjectOpenHashSet<UUID> nativePlayers = new ObjectOpenHashSet<>(16);
    private final Int2ObjectOpenHashMap<UUID> nativeEntityIds = new Int2ObjectOpenHashMap<>(16);
    private final Set<UUID> hiddenTargets = ConcurrentHashMap.newKeySet();
    private final Object2ObjectOpenHashMap<UUID, TrackedReplica> active = new Object2ObjectOpenHashMap<>(16);
    private final IntOpenHashSet activeReplicaIds = new IntOpenHashSet(16);
    private final Object2ObjectOpenHashMap<UUID, FarPlayerIndex.Snapshot> desiredScratch = new Object2ObjectOpenHashMap<>(32);
    private final Predicate<UUID> eligiblePredicate = this::isEligible;
    private final Predicate<UUID> activePredicate = active::containsKey;

    private FarPlayerIndex.Snapshot[] candidateSnaps = new FarPlayerIndex.Snapshot[32];
    private double[] candidateDistSq = new double[32];

    private volatile int activeCount;
    private long packetsSent;
    private long removePacketsSent;
    private long suppressedUpdates;

    public static double effectiveMinDistSq(int serverPlayerTrackingRange, int vanillaViewDistanceChunks) {
        int nativeRange = Math.max(0, serverPlayerTrackingRange);
        if (vanillaViewDistanceChunks > 0) {
            nativeRange = Math.min(nativeRange, vanillaViewDistanceChunks << 4);
        }
        double d = Math.min(MIN_FAR_DIST, nativeRange * 0.75);
        return d * d;
    }

    static int cadenceTicks(double distSq) {
        if (distSq <= TIER1_MAX_DIST * TIER1_MAX_DIST) return TIER1_TICKS;
        if (distSq <= TIER2_MAX_DIST * TIER2_MAX_DIST) return TIER2_TICKS;
        return TIER3_TICKS;
    }

    static int angleDelta(byte a, byte b) {
        return Math.abs((byte) (a - b));
    }

    private boolean isEligible(UUID id) {
        return !knownProfiles.isEmpty() && knownProfiles.contains(id)
            && (nativePlayers.isEmpty() || !nativePlayers.contains(id))
            && (hiddenTargets.isEmpty() || !hiddenTargets.contains(id));
    }

    public void setHidden(UUID targetUuid, boolean hidden) {
        if (hidden) hiddenTargets.add(targetUuid);
        else hiddenTargets.remove(targetUuid);
    }

    // EventLoop-only immediate despawn if the target is still marked hidden (safe against hide->show races).
    public void despawnIfHidden(ChannelHandlerContext ctx, UUID targetUuid) {
        if (!hiddenTargets.contains(targetUuid)) return;
        TrackedReplica replica = active.remove(targetUuid);
        if (replica == null) return;
        activeReplicaIds.remove(replica.replicaId);
        activeCount = active.size();
        if (ctx != null && !ctx.isRemoved()) {
            ctx.writeAndFlush(FarPlayerPackets.removeEntities(replica.replicaId));
            removePacketsSent++;
            packetsSent++;
        }
    }

    boolean isHiddenForTest(UUID targetUuid) {
        return hiddenTargets.contains(targetUuid);
    }

    // EventLoop-only batched eviction when horizon chunks are unloaded outside the viewer's radius.
    public boolean evictWithoutChunk(ChannelHandlerContext ctx, LongPredicate chunkLoaded) {
        if (active.isEmpty() || chunkLoaded == null) return false;
        IntArrayList toRemove = null;
        var it = active.object2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            TrackedReplica tracked = it.next().getValue();
            if (!chunkLoaded.test(tracked.lastSnap.chunkPos())) {
                it.remove();
                activeReplicaIds.remove(tracked.replicaId);
                if (toRemove == null) toRemove = new IntArrayList(4);
                toRemove.add(tracked.replicaId);
            }
        }
        if (toRemove == null) return false;
        activeCount = active.size();
        if (ctx != null && !ctx.isRemoved()) {
            ctx.write(FarPlayerPackets.removeEntities(toRemove));
            removePacketsSent++;
            packetsSent++;
        }
        return true;
    }

    public boolean hasActiveReplicas() {
        return !activeReplicaIds.isEmpty();
    }

    public boolean isReplicaInteraction(Object inboundMsg) {
        return !activeReplicaIds.isEmpty() && FarPlayerPackets.isReplicaInteraction(inboundMsg, activeReplicaIds);
    }

    // Returns a RemoveEntities packet to be bundled atomically before the vanilla AddEntity packet
    // when a far-player replica was active for this UUID, or null when no eviction is needed.
    public ClientboundRemoveEntitiesPacket onOutboundAddEntity(ClientboundAddEntityPacket packet) {
        if (!FarPlayerPackets.isPlayer(packet)) return null;
        UUID uuid = packet.getUUID();
        nativePlayers.add(uuid);
        nativeEntityIds.put(packet.getId(), uuid);
        TrackedReplica replica = active.remove(uuid);
        if (replica == null) return null;
        activeReplicaIds.remove(replica.replicaId);
        activeCount = active.size();
        removePacketsSent++;
        packetsSent++;
        return FarPlayerPackets.removeEntities(replica.replicaId);
    }

    public void onOutboundRemoveEntities(ClientboundRemoveEntitiesPacket packet) {
        if (nativeEntityIds.isEmpty()) return;
        var ids = FarPlayerPackets.removeEntityIds(packet);
        for (int i = 0, n = ids.size(); i < n; i++) {
            UUID uuid = nativeEntityIds.remove(ids.getInt(i));
            if (uuid != null) nativePlayers.remove(uuid);
        }
    }

    public void onOutboundPlayerInfoUpdate(ClientboundPlayerInfoUpdatePacket packet) {
        if (!packet.actions().contains(ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER)) return;
        for (var entry : packet.entries()) {
            knownProfiles.add(entry.profileId());
        }
    }

    public void onOutboundPlayerInfoRemove(ChannelHandlerContext ctx, ClientboundPlayerInfoRemovePacket packet) {
        IntArrayList toRemove = null;
        for (UUID uuid : packet.profileIds()) {
            knownProfiles.remove(uuid);
            hiddenTargets.remove(uuid);
            TrackedReplica replica = active.remove(uuid);
            if (replica != null) {
                activeReplicaIds.remove(replica.replicaId);
                if (toRemove == null) toRemove = new IntArrayList(4);
                toRemove.add(replica.replicaId);
            }
        }
        if (toRemove != null) {
            activeCount = active.size();
            ctx.write(FarPlayerPackets.removeEntities(toRemove));
            removePacketsSent++;
            packetsSent++;
        }
    }

    public void sync(ChannelHandlerContext ctx, FarPlayerIndex index, UUID viewerUuid, UUID worldUid,
              double vx, double vz, int horizonBlocks, long tick, Settings.FarPlayers config) {
        sync(ctx, index, viewerUuid, worldUid, vx, vz, horizonBlocks,
            MIN_FAR_DIST * MIN_FAR_DIST, tick, config);
    }

    public void sync(ChannelHandlerContext ctx, FarPlayerIndex index, UUID viewerUuid, UUID worldUid,
              double vx, double vz, int horizonBlocks, double minDistSq, long tick, Settings.FarPlayers config) {
        sync(ctx, index, viewerUuid, worldUid, vx, vz, horizonBlocks, minDistSq, null, tick, config);
    }

    public void sync(ChannelHandlerContext ctx, FarPlayerIndex index, UUID viewerUuid, UUID worldUid,
              double vx, double vz, int horizonBlocks, double minDistSq, LongPredicate chunkLoaded,
              long tick, Settings.FarPlayers config) {
        if (ctx == null || ctx.isRemoved()) return;
        if (config == null || !config.enabled() || worldUid == null || horizonBlocks <= 0) {
            despawnAll(ctx, false);
            return;
        }

        int limit = config.maxPerViewer();
        if (limit > candidateSnaps.length) {
            candidateSnaps = new FarPlayerIndex.Snapshot[limit];
            candidateDistSq = new double[limit];
        }

        boolean hasActive = !active.isEmpty();
        double enterMaxDist = Math.min(config.maxDistance(), horizonBlocks);
        double exitMaxDist = hasActive ? Math.min(config.maxDistance() + EXIT_HYSTERESIS, horizonBlocks) : enterMaxDist;
        int candidateCount = index.nearestInto(
            worldUid, viewerUuid, vx, vz, minDistSq, enterMaxDist, exitMaxDist, limit,
            eligiblePredicate, hasActive ? activePredicate : null, chunkLoaded,
            candidateSnaps, candidateDistSq
        );
        if (candidateCount == 0) {
            if (hasActive) despawnAll(ctx, false);
            return;
        }

        // 1. Batched despawn of any active replica that is no longer desired or changed replicaId.
        IntArrayList toRemove = null;
        if (hasActive) {
            for (int i = 0; i < candidateCount; i++) {
                var snap = candidateSnaps[i];
                desiredScratch.put(snap.uuid(), snap);
            }
            var it = active.object2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                var entry = it.next();
                FarPlayerIndex.Snapshot next = desiredScratch.get(entry.getKey());
                TrackedReplica tracked = entry.getValue();
                if (next == null || next.replicaId() != tracked.replicaId) {
                    it.remove();
                    activeReplicaIds.remove(tracked.replicaId);
                    if (toRemove == null) toRemove = new IntArrayList(4);
                    toRemove.add(tracked.replicaId);
                }
            }
            desiredScratch.clear();
        }
        boolean wrote = false;
        if (toRemove != null) {
            ctx.write(FarPlayerPackets.removeEntities(toRemove));
            removePacketsSent++;
            packetsSent++;
            wrote = true;
        }

        // 2. Spawn new replicas and apply LOD-paced, deadband-filtered delta updates to existing ones.
        for (int i = 0; i < candidateCount; i++) {
            var snap = candidateSnaps[i];
            candidateSnaps[i] = null; // Release reference promptly for GC
            double viewerDistSq = candidateDistSq[i];
            int cadence = cadenceTicks(viewerDistSq);

            TrackedReplica tracked = active.get(snap.uuid());
            if (tracked == null) {
                tracked = new TrackedReplica(snap, tick + cadence);
                active.put(snap.uuid(), tracked);
                activeReplicaIds.add(snap.replicaId());
                spawnReplica(ctx, snap, tracked);
                wrote = true;
                continue;
            }

            if (tick < tracked.nextSyncTick) continue;
            tracked.nextSyncTick = tick + cadence;
            if (updateReplica(ctx, snap, tracked, viewerDistSq)) {
                wrote = true;
            } else {
                suppressedUpdates++;
            }
        }

        int sz = active.size();
        if (sz != activeCount) activeCount = sz;
        if (wrote) ctx.flush();
    }

    private void spawnReplica(ChannelHandlerContext ctx, FarPlayerIndex.Snapshot snap, TrackedReplica tracked) {
        List<Packet<? super ClientGamePacketListener>> bundle = new ArrayList<>(4);
        bundle.add(FarPlayerPackets.addEntity(
            snap.replicaId(), snap.uuid(), snap.x(), snap.y(), snap.z(),
            snap.pitch(), snap.yaw(), Mth.unpackDegrees(snap.headYawByte())
        ));
        if (snap.metaPacket() != null) bundle.add(snap.metaPacket());
        if (snap.scalePacket() != null) {
            bundle.add(snap.scalePacket());
            tracked.sentScale = snap.scale();
        }
        tracked.sentEquipment = snap.equipment();
        tracked.sentEquipHash = snap.equipHash();
        if (snap.hasEquipment()) {
            var equipPkt = FarPlayerPackets.equipmentSpawn(snap.replicaId(), snap.equipment());
            if (equipPkt != null) bundle.add(equipPkt);
        }
        ctx.write(FarPlayerPackets.bundle(bundle));
        packetsSent++;
    }

    private boolean updateReplica(ChannelHandlerContext ctx, FarPlayerIndex.Snapshot snap, TrackedReplica tracked, double viewerDistSq) {
        if (snap == tracked.lastSnap) {
            return maybeEmitSwing(ctx, snap, tracked, viewerDistSq);
        }
        tracked.lastSnap = snap;
        boolean sentAny = false;
        double dx = snap.x() - tracked.sentX;
        double dy = snap.y() - tracked.sentY;
        double dz = snap.z() - tracked.sentZ;
        boolean posChanged = (dx * dx + dy * dy + dz * dz) >= POS_DEADBAND_SQ;
        boolean rotChanged = angleDelta(snap.yawByte(), tracked.sentYaw) >= ROT_DEADBAND
            || angleDelta(snap.pitchByte(), tracked.sentPitch) >= ROT_DEADBAND;
        boolean groundChanged = snap.onGround() != tracked.sentOnGround;

        if (posChanged) {
            Vec3 targetPos = new Vec3(snap.x(), snap.y(), snap.z());
            Packet<?> relativeMove = FarPlayerPackets.tryRelativeMove(
                snap.replicaId(), tracked.posCodec, targetPos,
                rotChanged, snap.yawByte(), snap.pitchByte(), snap.onGround()
            );
            if (relativeMove != null) {
                Vec3 quantizedBase = tracked.posCodec.getBase();
                tracked.sentX = quantizedBase.x;
                tracked.sentY = quantizedBase.y;
                tracked.sentZ = quantizedBase.z;
                ctx.write(relativeMove);
                if (rotChanged) {
                    tracked.sentYaw = snap.yawByte();
                    tracked.sentPitch = snap.pitchByte();
                }
            } else {
                ctx.write(FarPlayerPackets.positionSync(
                    snap.replicaId(), snap.x(), snap.y(), snap.z(),
                    snap.yaw(), snap.pitch(), Mth.unpackDegrees(snap.headYawByte()), snap.onGround()
                ));
                tracked.posCodec.setBase(targetPos);
                tracked.sentX = snap.x();
                tracked.sentY = snap.y();
                tracked.sentZ = snap.z();
                tracked.sentYaw = snap.yawByte();
                tracked.sentPitch = snap.pitchByte();
                if (FarPlayerPackets.POSITION_SYNC_HAS_HEAD_YAW) {
                    tracked.sentHeadYaw = snap.headYawByte();
                }
            }
            tracked.sentOnGround = snap.onGround();
            packetsSent++;
            sentAny = true;
        } else if (rotChanged || groundChanged) {
            ctx.write(FarPlayerPackets.moveRot(
                snap.replicaId(), snap.yawByte(), snap.pitchByte(), snap.onGround()
            ));
            tracked.sentYaw = snap.yawByte();
            tracked.sentPitch = snap.pitchByte();
            tracked.sentOnGround = snap.onGround();
            packetsSent++;
            sentAny = true;
        }

        if (angleDelta(snap.headYawByte(), tracked.sentHeadYaw) >= ROT_DEADBAND && snap.headPacket() != null) {
            ctx.write(snap.headPacket());
            tracked.sentHeadYaw = snap.headYawByte();
            packetsSent++;
            sentAny = true;
        }

        if (snap.metaHash() != tracked.sentMetaHash) {
            var metaDiff = FarPlayerPackets.entityDataDiff(
                snap.replicaId(),
                tracked.sentFlags, tracked.sentLivingFlags, tracked.sentPose, tracked.sentMainHand, tracked.sentSkinParts,
                snap.flags(), snap.livingFlags(), snap.pose(), snap.mainHand(), snap.skinParts()
            );
            if (metaDiff != null) {
                ctx.write(metaDiff);
                packetsSent++;
                sentAny = true;
            }
            tracked.sentFlags = snap.flags();
            tracked.sentLivingFlags = snap.livingFlags();
            tracked.sentPose = snap.pose();
            tracked.sentMainHand = snap.mainHand();
            tracked.sentSkinParts = snap.skinParts();
            tracked.sentMetaHash = snap.metaHash();
        }

        if (Math.abs(snap.scale() - tracked.sentScale) >= SCALE_DEADBAND) {
            var pkt = snap.scalePacket() != null
                ? snap.scalePacket()
                : FarPlayerPackets.scaleAttribute(snap.replicaId(), snap.scale());
            ctx.write(pkt);
            tracked.sentScale = snap.scale();
            packetsSent++;
            sentAny = true;
        }

        if (snap.equipHash() != tracked.sentEquipHash) {
            var equipDiff = FarPlayerPackets.equipmentDiff(snap.replicaId(), tracked.sentEquipment, snap.equipment());
            if (equipDiff != null) {
                ctx.write(equipDiff);
                packetsSent++;
                sentAny = true;
            }
            tracked.sentEquipment = snap.equipment();
            tracked.sentEquipHash = snap.equipHash();
        }

        if (maybeEmitSwing(ctx, snap, tracked, viewerDistSq)) {
            sentAny = true;
        }
        return sentAny;
    }

    private boolean maybeEmitSwing(ChannelHandlerContext ctx, FarPlayerIndex.Snapshot snap, TrackedReplica tracked, double viewerDistSq) {
        int swingSeq = snap.swingSeq();
        if (swingSeq == tracked.sentSwingSeq) return false;
        tracked.sentSwingSeq = swingSeq;
        if (viewerDistSq <= TIER1_MAX_DIST * TIER1_MAX_DIST
            && System.nanoTime() - snap.swingAtNanos() <= SWING_MAX_AGE_NANOS) {
            var swingPkt = snap.swingPacket();
            if (swingPkt != null) {
                ctx.write(swingPkt);
                packetsSent++;
                return true;
            }
        }
        return false;
    }

    public void despawnReplicas(ChannelHandlerContext ctx) {
        despawnAll(ctx, false);
    }

    public void reset(ChannelHandlerContext ctx, boolean clientClearsEntities, boolean clearProfiles) {
        nativePlayers.clear();
        nativeEntityIds.clear();
        if (clearProfiles) {
            knownProfiles.clear();
            hiddenTargets.clear();
        }
        despawnAll(ctx, clientClearsEntities);
    }

    private void despawnAll(ChannelHandlerContext ctx, boolean silent) {
        if (active.isEmpty()) return;
        if (!silent && ctx != null && !ctx.isRemoved()) {
            IntArrayList ids = new IntArrayList(active.size());
            for (var tracked : active.values()) ids.add(tracked.replicaId);
            ctx.writeAndFlush(FarPlayerPackets.removeEntities(ids));
            removePacketsSent++;
            packetsSent++;
        }
        active.clear();
        activeReplicaIds.clear();
        activeCount = 0;
    }

    public int activeCount() {
        return activeCount;
    }

    long packetsSent() {
        return packetsSent;
    }

    long removePacketsSent() {
        return removePacketsSent;
    }

    long suppressedUpdates() {
        return suppressedUpdates;
    }

    boolean isNativeTracked(UUID uuid) {
        return nativePlayers.contains(uuid);
    }

    // Package-private test helper for seeding known player profiles without constructing NMS ServerPlayer.
    void addKnownProfileForTest(UUID uuid) {
        knownProfiles.add(uuid);
    }

    boolean isReplicaActive(UUID uuid) {
        return active.containsKey(uuid);
    }
}
