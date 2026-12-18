package dev.skyhorizons.farplayer;

import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.nms.NmsEntityPackets;
import dev.skyhorizons.stream.PacketObserver;
import io.netty.channel.ChannelHandlerContext;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Per-viewer Netty-thread far-player replica session implementing {@link PacketObserver}.
 */
public final class FarPlayerSession implements PacketObserver {
    static final double MIN_FAR_DIST = 32.0;
    public static final double DEFAULT_MIN_DIST_SQ = MIN_FAR_DIST * MIN_FAR_DIST;
    static final double TIER1_MAX_DIST = 200.0, TIER2_MAX_DIST = 350.0;
    public static final int TIER1_TICKS = 5;
    static final int TIER2_TICKS = 10, TIER3_TICKS = 20;
    static final double POS_DEADBAND_SQ = 0.25 * 0.25, SCALE_DEADBAND = 0.01, EXIT_HYSTERESIS = 16.0;
    static final int ROT_DEADBAND = 4;
    static final long SWING_MAX_AGE_NANOS = 400_000_000L;

    private static final class TrackedReplica {
        final UUID uuid;
        final int replicaId;
        final VecDeltaCodec posCodec = new VecDeltaCodec();
        double sentX, sentY, sentZ, sentScale = 1.0;
        byte sentYaw, sentPitch, sentHeadYaw, sentFlags, sentLivingFlags, sentSkinParts;
        boolean sentOnGround;
        Pose sentPose;
        HumanoidArm sentMainHand;
        long sentMetaHash, sentEquipHash, nextSyncTick;
        ItemStack[] sentEquipment;
        int sentSwingSeq;
        FarPlayerIndex.Snapshot lastSnap;

        TrackedReplica(FarPlayerIndex.Snapshot s, long nextSyncTick) {
            this.uuid = s.uuid();
            this.replicaId = s.replicaId();
            this.lastSnap = s;
            this.posCodec.setBase(new Vec3(s.x(), s.y(), s.z()));
            this.sentX = s.x(); this.sentY = s.y(); this.sentZ = s.z();
            this.sentYaw = s.yawByte(); this.sentPitch = s.pitchByte(); this.sentHeadYaw = s.headYawByte();
            this.sentOnGround = s.onGround();
            this.sentFlags = s.flags(); this.sentLivingFlags = s.livingFlags(); this.sentSkinParts = s.skinParts();
            this.sentPose = s.pose(); this.sentMainHand = s.mainHand();
            this.sentMetaHash = s.metaHash(); this.sentSwingSeq = s.swingSeq();
            this.nextSyncTick = nextSyncTick;
        }
    }

    private final FarPlayerIndex index;
    private final Supplier<PluginConfig.FarPlayers> configSupplier;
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

    public FarPlayerSession(FarPlayerIndex index, Supplier<PluginConfig.FarPlayers> configSupplier) {
        this.index = index;
        this.configSupplier = configSupplier;
    }

    public static double effectiveMinDistSq(int serverPlayerTrackingRange, int vanillaViewDistanceChunks) {
        int nativeRange = Math.max(0, serverPlayerTrackingRange);
        if (vanillaViewDistanceChunks > 0) nativeRange = Math.min(nativeRange, vanillaViewDistanceChunks << 4);
        double d = Math.min(MIN_FAR_DIST, nativeRange * 0.75);
        return d * d;
    }

    static int cadenceTicks(double distSq) {
        return distSq <= TIER1_MAX_DIST * TIER1_MAX_DIST ? TIER1_TICKS
            : (distSq <= TIER2_MAX_DIST * TIER2_MAX_DIST ? TIER2_TICKS : TIER3_TICKS);
    }

    static int angleDelta(byte a, byte b) { return Math.abs((byte) (a - b)); }

    private boolean isEligible(UUID id) {
        return !knownProfiles.isEmpty() && knownProfiles.contains(id)
            && (nativePlayers.isEmpty() || !nativePlayers.contains(id))
            && (hiddenTargets.isEmpty() || !hiddenTargets.contains(id));
    }

    public void setHidden(ChannelHandlerContext ctx, UUID targetUuid, boolean hidden) {
        if (!hidden) { hiddenTargets.remove(targetUuid); return; }
        hiddenTargets.add(targetUuid);
        if (activeCount == 0 || ctx == null || ctx.isRemoved()) return;
        ctx.executor().execute(() -> {
            if (!ctx.isRemoved() && hiddenTargets.contains(targetUuid)) {
                TrackedReplica r = active.remove(targetUuid);
                if (r != null) {
                    activeReplicaIds.remove(r.replicaId);
                    activeCount = active.size();
                    ctx.writeAndFlush(NmsEntityPackets.removeEntities(r.replicaId));
                }
            }
        });
    }

    @Override
    public boolean onInbound(ChannelHandlerContext ctx, Object msg, UUID playerUuid) {
        if (!activeReplicaIds.isEmpty() && NmsEntityPackets.isReplicaInteraction(msg, activeReplicaIds)) return true;
        if (msg.getClass() == NmsEntityPackets.INBOUND_SWING_CLASS && playerUuid != null) {
            var cfg = configSupplier.get();
            int hand = cfg != null && cfg.enabled() ? NmsEntityPackets.inboundSwingHand(msg) : -1;
            if (hand >= 0) index.recordSwing(playerUuid, hand == 1);
        }
        return false;
    }

    @Override
    public Object onOutbound(ChannelHandlerContext ctx, Object msg, UUID playerUuid, int selfEntityId) {
        if (msg instanceof ClientboundAddEntityPacket add && NmsEntityPackets.isPlayer(add)) {
            UUID uuid = add.getUUID();
            nativePlayers.add(uuid);
            nativeEntityIds.put(add.getId(), uuid);
            TrackedReplica r = active.remove(uuid);
            if (r != null) {
                activeReplicaIds.remove(r.replicaId);
                activeCount = active.size();
                return NmsEntityPackets.bundle(List.of(NmsEntityPackets.removeEntities(r.replicaId), add));
            }
        } else if (msg instanceof ClientboundRemoveEntitiesPacket remove && !nativeEntityIds.isEmpty()) {
            var ids = NmsEntityPackets.removeEntityIds(remove);
            for (int i = 0, n = ids.size(); i < n; i++) {
                UUID uuid = nativeEntityIds.remove(ids.getInt(i));
                if (uuid != null) nativePlayers.remove(uuid);
            }
        } else if (msg instanceof ClientboundPlayerInfoUpdatePacket info
            && info.actions().contains(ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER)) {
            for (var e : info.entries()) knownProfiles.add(e.profileId());
        } else if (msg instanceof ClientboundPlayerInfoRemovePacket remove) {
            IntArrayList toRemove = null;
            for (UUID uuid : remove.profileIds()) {
                knownProfiles.remove(uuid);
                hiddenTargets.remove(uuid);
                TrackedReplica r = active.remove(uuid);
                if (r != null) {
                    activeReplicaIds.remove(r.replicaId);
                    if (toRemove == null) toRemove = new IntArrayList(4);
                    toRemove.add(r.replicaId);
                }
            }
            if (toRemove != null) {
                activeCount = active.size();
                ctx.write(NmsEntityPackets.removeEntities(toRemove));
            }
        } else if (msg.getClass() == NmsEntityPackets.OUTBOUND_SWING_CLASS && selfEntityId >= 0 && playerUuid != null) {
            int hand = NmsEntityPackets.outboundSelfSwingHand(msg, selfEntityId);
            if (hand >= 0) {
                var cfg = configSupplier.get();
                if (cfg != null && cfg.enabled()) index.recordSwing(playerUuid, hand == 1);
            }
        }
        return msg;
    }

    @Override
    public void onTick(
        ChannelHandlerContext ctx, UUID playerUuid, UUID worldUid,
        double x, double z, int horizonChunks, int trackingRange, int nativeRadius,
        LongPredicate chunkLoaded, long tick
    ) {
        if ((tick % TIER1_TICKS) != 0) return;
        PluginConfig.FarPlayers cfg = configSupplier.get();
        if (cfg == null || !cfg.enabled()) { if (!active.isEmpty()) despawnAll(ctx, false); return; }
        if (active.isEmpty() && (worldUid == null || !index.hasTargetsInWorld(worldUid))) return;
        sync(ctx, playerUuid, worldUid, x, z, horizonChunks <= 0 ? 0 : horizonChunks << 4,
            effectiveMinDistSq(trackingRange, nativeRadius), chunkLoaded, tick, cfg);
    }

    @Override
    public void onChunksUnloaded(ChannelHandlerContext ctx, LongPredicate chunkLoaded) {
        if (active.isEmpty() || chunkLoaded == null) return;
        IntArrayList toRemove = null;
        for (var it = active.object2ObjectEntrySet().fastIterator(); it.hasNext();) {
            TrackedReplica tracked = it.next().getValue();
            if (!chunkLoaded.test(tracked.lastSnap.chunkPos())) {
                it.remove();
                activeReplicaIds.remove(tracked.replicaId);
                if (toRemove == null) toRemove = new IntArrayList(4);
                toRemove.add(tracked.replicaId);
            }
        }
        if (toRemove != null) {
            activeCount = active.size();
            if (ctx != null && !ctx.isRemoved()) ctx.write(NmsEntityPackets.removeEntities(toRemove));
        }
    }

    @Override
    public void onReset(ChannelHandlerContext ctx, boolean dimensionChanged, boolean clearTabInfo) {
        nativePlayers.clear();
        nativeEntityIds.clear();
        if (clearTabInfo) { knownProfiles.clear(); hiddenTargets.clear(); }
        despawnAll(ctx, dimensionChanged);
    }

    @Override
    public int activeCount() { return activeCount; }

    void sync(
        ChannelHandlerContext ctx, UUID viewerUuid, UUID worldUid,
        double vx, double vz, int horizonBlocks, double minDistSq, LongPredicate chunkLoaded,
        long tick, PluginConfig.FarPlayers config
    ) {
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
        double enterMax = Math.min(config.maxDistance(), horizonBlocks);
        double exitMax = hasActive ? Math.min(config.maxDistance() + EXIT_HYSTERESIS, horizonBlocks) : enterMax;
        int candidateCount = index.nearestInto(worldUid, viewerUuid, vx, vz, minDistSq, enterMax, exitMax, limit,
            eligiblePredicate, hasActive ? activePredicate : null, chunkLoaded, candidateSnaps, candidateDistSq);
        if (candidateCount == 0) {
            if (hasActive) despawnAll(ctx, false);
            return;
        }

        IntArrayList toRemove = null;
        if (hasActive) {
            for (int i = 0; i < candidateCount; i++) desiredScratch.put(candidateSnaps[i].uuid(), candidateSnaps[i]);
            for (var it = active.object2ObjectEntrySet().fastIterator(); it.hasNext();) {
                var e = it.next();
                FarPlayerIndex.Snapshot next = desiredScratch.get(e.getKey());
                TrackedReplica tracked = e.getValue();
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
        if (toRemove != null) { ctx.write(NmsEntityPackets.removeEntities(toRemove)); wrote = true; }

        for (int i = 0; i < candidateCount; i++) {
            var snap = candidateSnaps[i];
            candidateSnaps[i] = null;
            double distSq = candidateDistSq[i];
            int cadence = cadenceTicks(distSq);
            TrackedReplica tracked = active.get(snap.uuid());
            if (tracked == null) {
                tracked = new TrackedReplica(snap, tick + cadence);
                active.put(snap.uuid(), tracked);
                activeReplicaIds.add(snap.replicaId());
                spawnReplica(ctx, snap, tracked);
                wrote = true;
            } else if (tick >= tracked.nextSyncTick) {
                tracked.nextSyncTick = tick + cadence;
                if (updateReplica(ctx, snap, tracked, distSq)) wrote = true;
            }
        }
        int sz = active.size();
        if (sz != activeCount) activeCount = sz;
        if (wrote) ctx.flush();
    }

    private void spawnReplica(ChannelHandlerContext ctx, FarPlayerIndex.Snapshot snap, TrackedReplica tracked) {
        List<Packet<? super ClientGamePacketListener>> bundle = new ArrayList<>(4);
        bundle.add(NmsEntityPackets.addEntity(snap.replicaId(), snap.uuid(), snap.x(), snap.y(), snap.z(),
            snap.pitch(), snap.yaw(), Mth.unpackDegrees(snap.headYawByte())));
        if (snap.metaPacket() != null) bundle.add(snap.metaPacket());
        if (snap.scalePacket() != null) { bundle.add(snap.scalePacket()); tracked.sentScale = snap.scale(); }
        tracked.sentEquipment = snap.equipment();
        tracked.sentEquipHash = snap.equipHash();
        if (snap.hasEquipment()) {
            var equipPkt = NmsEntityPackets.equipmentSpawn(snap.replicaId(), snap.equipment());
            if (equipPkt != null) bundle.add(equipPkt);
        }
        ctx.write(NmsEntityPackets.bundle(bundle));
    }

    private boolean updateReplica(ChannelHandlerContext ctx, FarPlayerIndex.Snapshot snap, TrackedReplica t, double viewerDistSq) {
        if (snap == t.lastSnap) return maybeEmitSwing(ctx, snap, t, viewerDistSq);
        t.lastSnap = snap;
        boolean sentAny = false;
        double dx = snap.x() - t.sentX, dy = snap.y() - t.sentY, dz = snap.z() - t.sentZ;
        boolean posChanged = (dx * dx + dy * dy + dz * dz) >= POS_DEADBAND_SQ;
        boolean rotChanged = angleDelta(snap.yawByte(), t.sentYaw) >= ROT_DEADBAND
            || angleDelta(snap.pitchByte(), t.sentPitch) >= ROT_DEADBAND;

        if (posChanged) {
            Vec3 targetPos = new Vec3(snap.x(), snap.y(), snap.z());
            Packet<?> rel = NmsEntityPackets.tryRelativeMove(snap.replicaId(), t.posCodec, targetPos,
                rotChanged, snap.yawByte(), snap.pitchByte(), snap.onGround());
            if (rel != null) {
                Vec3 q = t.posCodec.getBase();
                t.sentX = q.x; t.sentY = q.y; t.sentZ = q.z;
                ctx.write(rel);
                if (rotChanged) { t.sentYaw = snap.yawByte(); t.sentPitch = snap.pitchByte(); }
            } else {
                ctx.write(NmsEntityPackets.positionSync(snap.replicaId(), snap.x(), snap.y(), snap.z(),
                    snap.yaw(), snap.pitch(), Mth.unpackDegrees(snap.headYawByte()), snap.onGround()));
                t.posCodec.setBase(targetPos);
                t.sentX = snap.x(); t.sentY = snap.y(); t.sentZ = snap.z();
                t.sentYaw = snap.yawByte(); t.sentPitch = snap.pitchByte();
                if (NmsEntityPackets.POSITION_SYNC_HAS_HEAD_YAW) t.sentHeadYaw = snap.headYawByte();
            }
            t.sentOnGround = snap.onGround();
            sentAny = true;
        } else if (rotChanged || snap.onGround() != t.sentOnGround) {
            ctx.write(NmsEntityPackets.moveRot(snap.replicaId(), snap.yawByte(), snap.pitchByte(), snap.onGround()));
            t.sentYaw = snap.yawByte(); t.sentPitch = snap.pitchByte(); t.sentOnGround = snap.onGround();
            sentAny = true;
        }

        if (angleDelta(snap.headYawByte(), t.sentHeadYaw) >= ROT_DEADBAND && snap.headPacket() != null) {
            ctx.write(snap.headPacket());
            t.sentHeadYaw = snap.headYawByte();
            sentAny = true;
        }
        if (snap.metaHash() != t.sentMetaHash) {
            var diff = NmsEntityPackets.entityDataDiff(snap.replicaId(),
                t.sentFlags, t.sentLivingFlags, t.sentPose, t.sentMainHand, t.sentSkinParts,
                snap.flags(), snap.livingFlags(), snap.pose(), snap.mainHand(), snap.skinParts());
            if (diff != null) { ctx.write(diff); sentAny = true; }
            t.sentFlags = snap.flags(); t.sentLivingFlags = snap.livingFlags(); t.sentPose = snap.pose();
            t.sentMainHand = snap.mainHand(); t.sentSkinParts = snap.skinParts(); t.sentMetaHash = snap.metaHash();
        }
        if (Math.abs(snap.scale() - t.sentScale) >= SCALE_DEADBAND) {
            ctx.write(snap.scalePacket() != null ? snap.scalePacket() : NmsEntityPackets.scaleAttribute(snap.replicaId(), snap.scale()));
            t.sentScale = snap.scale();
            sentAny = true;
        }
        if (snap.equipHash() != t.sentEquipHash) {
            var diff = NmsEntityPackets.equipmentDiff(snap.replicaId(), t.sentEquipment, snap.equipment());
            if (diff != null) { ctx.write(diff); sentAny = true; }
            t.sentEquipment = snap.equipment(); t.sentEquipHash = snap.equipHash();
        }
        return maybeEmitSwing(ctx, snap, t, viewerDistSq) || sentAny;
    }

    private boolean maybeEmitSwing(ChannelHandlerContext ctx, FarPlayerIndex.Snapshot snap, TrackedReplica t, double viewerDistSq) {
        int seq = snap.swingSeq();
        if (seq == t.sentSwingSeq) return false;
        t.sentSwingSeq = seq;
        if (viewerDistSq <= TIER1_MAX_DIST * TIER1_MAX_DIST
            && System.nanoTime() - snap.swingAtNanos() <= SWING_MAX_AGE_NANOS && snap.swingPacket() != null) {
            ctx.write(snap.swingPacket());
            return true;
        }
        return false;
    }

    private void despawnAll(ChannelHandlerContext ctx, boolean silent) {
        if (active.isEmpty()) return;
        if (!silent && ctx != null && !ctx.isRemoved()) {
            IntArrayList ids = new IntArrayList(active.size());
            for (var tracked : active.values()) ids.add(tracked.replicaId);
            ctx.writeAndFlush(NmsEntityPackets.removeEntities(ids));
        }
        active.clear();
        activeReplicaIds.clear();
        activeCount = 0;
    }

    void addKnownProfileForTest(UUID uuid) { knownProfiles.add(uuid); }
    boolean isReplicaActive(UUID uuid) { return active.containsKey(uuid); }
}
