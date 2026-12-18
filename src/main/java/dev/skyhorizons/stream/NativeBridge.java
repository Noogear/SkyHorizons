package dev.skyhorizons.stream;

import dev.skyhorizons.Settings;
import dev.skyhorizons.SkyHorizons;
import dev.skyhorizons.chunk.ChunkSource;
import dev.skyhorizons.command.StatsFormatter;
import dev.skyhorizons.farplayer.FarPlayerIndex;
import dev.skyhorizons.farplayer.FarPlayerPackets;
import dev.skyhorizons.farplayer.FarPlayerTracker;
import dev.skyhorizons.nms.PacketAccess;

import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.flush.FlushConsolidationHandler;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public final class NativeBridge extends ChannelDuplexHandler {
    public static final String NAME = "skyhorizons";
    private static final String FLUSH_NAME = "skyhorizons_flush";

    private final SkyHorizons plugin;
    private final HorizonPacer pacer;
    public final FarPlayerTracker farPlayers = new FarPlayerTracker();
    private volatile int nativeRadius, advertised, target, client = 96;
    private int farTrackingRange = -1;
    private int farFallbackRadius;
    private double farMinDistSq = FarPlayerTracker.DEFAULT_MIN_DIST_SQ;
    private ResourceKey<Level> networkDimension;
    private ChannelHandlerContext context;
    private ClientboundSetChunkCacheCenterPacket center;
    private FlushConsolidationHandler flushConsolidation;
    private boolean inNativeBatch;
    private int suppressedInBatch;

    // Netty-driven session state (eliminates 1-tick EntityScheduler polling and cross-thread lambda churn).
    private volatile UUID playerUuid;
    private volatile int selfEntityId = -1;
    private volatile ServerLevel sessionLevel;
    private volatile ChunkSource sessionSource;
    private volatile UUID sessionWorldUid;
    private volatile int permittedDistance;
    private volatile int vanillaSendDistance = 2;
    private double playerX, playerY = 64.0, playerZ;
    private double lastTickX, lastTickZ;
    private boolean hasLastTickPos;
    private ChunkSource lastTickSource;
    private long farTickCounter;
    private ScheduledFuture<?> nettyTickTask;

    public NativeBridge(SkyHorizons plugin) {
        this.plugin = plugin;
        pacer = new HorizonPacer(plugin);
    }

    // Package-private test helper for verifying same-dimension vs cross-dimension respawn resets.
    static boolean isDimensionChange(ResourceKey<Level> current, ResourceKey<Level> next) {
        return current == null || !current.equals(next);
    }

    static int advertisedRadius(int nativeRad, int horizonTarget) {
        if (horizonTarget <= nativeRad) return nativeRad;
        return Math.min(ChunkOrder.MAX_RADIUS + ChunkOrder.UNLOAD_MARGIN, horizonTarget + ChunkOrder.UNLOAD_MARGIN);
    }

    @Override public void handlerAdded(ChannelHandlerContext ctx) {
        context = ctx;
        pacer.bindDeltaSink(ctx);
    }

    @Override public void handlerRemoved(ChannelHandlerContext ctx) {
        cancelNettyTick();
        removeFlushConsolidation(ctx.pipeline());
        pacer.reset(ctx, true);
        farPlayers.reset(ctx, true, true);
    }

    private void cancelNettyTick() {
        var task = nettyTickTask;
        if (task != null) {
            task.cancel(false);
            nettyTickTask = null;
        }
    }

    public void bindSession(UUID uuid, int entityId, ServerLevel level, ChunkSource source,
                            double x, double y, double z, int permittedDist, int vanillaDist) {
        if (context == null || context.isRemoved()) return;
        this.playerUuid = uuid;
        this.selfEntityId = entityId;
        this.sessionLevel = level;
        this.sessionSource = source;
        this.sessionWorldUid = level != null ? level.uuid : null;
        this.permittedDistance = permittedDist;
        this.vanillaSendDistance = Math.max(2, vanillaDist);
        this.playerX = x;
        this.playerY = y;
        this.playerZ = z;
        this.lastTickX = x;
        this.lastTickZ = z;
        this.hasLastTickPos = true;
        this.lastTickSource = source;
        this.farTickCounter = Math.floorMod(uuid.hashCode(), FarPlayerTracker.TIER1_TICKS);
        updateFarTrackingRange(source != null ? source.playerTrackingRange : 0, this.vanillaSendDistance);
        pacer.wake();
        if (nettyTickTask == null) {
            nettyTickTask = context.executor().scheduleAtFixedRate(this::nettyTick, 50L, 50L, TimeUnit.MILLISECONDS);
        }
        nettyTick();
    }

    public void updateSessionWorld(ServerLevel level, ChunkSource source,
                                   double x, double y, double z, int permittedDist, int vanillaDist) {
        if (context == null || context.isRemoved()) return;
        this.sessionLevel = level;
        this.sessionSource = source;
        this.sessionWorldUid = level != null ? level.uuid : null;
        this.permittedDistance = permittedDist;
        this.vanillaSendDistance = Math.max(2, vanillaDist);
        this.playerX = x;
        this.playerY = y;
        this.playerZ = z;
        this.hasLastTickPos = false;
        this.lastTickSource = source;
        updateFarTrackingRange(source != null ? source.playerTrackingRange : 0, this.vanillaSendDistance);
        pacer.wake();
    }

    public void updateSessionPermission(int permittedDist, int vanillaDist) {
        this.permittedDistance = permittedDist;
        int v = Math.max(2, vanillaDist);
        if (v != this.vanillaSendDistance) {
            this.vanillaSendDistance = v;
            var src = sessionSource;
            updateFarTrackingRange(src != null ? src.playerTrackingRange : 0, v);
        }
        pacer.wake();
    }

    private void nettyTick() {
        var ctx = context;
        if (ctx == null || ctx.isRemoved() || !ctx.channel().isActive() || plugin.isStopped()) {
            cancelNettyTick();
            return;
        }
        UUID uuid = playerUuid;
        if (uuid == null) return;

        ChunkSource src = sessionSource;
        ServerLevel lvl = sessionLevel;
        if (lvl != null && (src == null || src.closed)) {
            src = plugin.worldSource(lvl);
            sessionSource = src;
            updateFarTrackingRange(src != null ? src.playerTrackingRange : 0, vanillaSendDistance);
        }
        int vanilla = nativeRadius > 0 ? nativeRadius : vanillaSendDistance;
        int horizonTarget = Math.min(permittedDistance, Math.max(2, client));
        int cx = center != null ? center.getX() : (Mth.floor(playerX) >> 4);
        int cz = center != null ? center.getZ() : (Mth.floor(playerZ) >> 4);

        if (!pacer.canSkipTick(src, cx, cz, src == null ? 0 : horizonTarget, vanilla)) {
            double moveDx = (!hasLastTickPos || src != lastTickSource) ? 0.0 : (playerX - lastTickX);
            double moveDz = (!hasLastTickPos || src != lastTickSource) ? 0.0 : (playerZ - lastTickZ);
            lastTickX = playerX;
            lastTickZ = playerZ;
            hasLastTickPos = true;
            lastTickSource = src;
            tick(src, cx, cz, horizonTarget, vanilla, moveDx, moveDz);
        }

        long currentFarTick = ++farTickCounter;
        if ((currentFarTick % FarPlayerTracker.TIER1_TICKS) == 0) {
            Settings.FarPlayers fpConfig = plugin.settings.farPlayers();
            if (fpConfig.enabled()) {
                UUID worldUid = src == null ? null : sessionWorldUid;
                if (farPlayers.hasActiveReplicas() || (worldUid != null && plugin.farPlayers.hasTargetsInWorld(worldUid))) {
                    tickFarPlayers(plugin.farPlayers, uuid, worldUid, playerX, playerZ, horizonTarget, currentFarTick, fpConfig);
                }
            }
        }
    }

    public void joined() {
        pacer.direct = DirectPath.bind(context);
        if (context != null && context.channel() instanceof SocketChannel && flushConsolidation == null) {
            var pipeline = context.pipeline();
            if (pipeline.get(FLUSH_NAME) == null) {
                flushConsolidation = new FlushConsolidationHandler(256, true);
                pipeline.addFirst(FLUSH_NAME, flushConsolidation);
            }
        }
    }

    private void removeFlushConsolidation(ChannelPipeline pipeline) {
        if (flushConsolidation != null) {
            if (pipeline.context(flushConsolidation) != null) pipeline.remove(flushConsolidation);
            flushConsolidation = null;
        }
    }

    public void updateRate(long rate) {
        pacer.updateRate(rate);
    }

    public boolean isRemoved() {
        var ctx = context;
        return ctx != null && ctx.isRemoved();
    }

    private void triggerVerticalUndergroundScan(double nx, double ny, double nz) {
        ChunkSource src = sessionSource;
        if (src == null || src.closed) return;
        int vanilla = nativeRadius > 0 ? nativeRadius : vanillaSendDistance;
        int horizonTarget = Math.min(permittedDistance, Math.max(2, client));
        if (horizonTarget > vanilla) {
            src.enqueueUndergroundScan(Mth.floor(nx), Mth.floor(ny), Mth.floor(nz), vanilla, horizonTarget);
        }
    }

    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof ServerboundMovePlayerPacket move) {
            if (move.hasPosition()) {
                double nx = move.getX(playerX), ny = move.getY(playerY), nz = move.getZ(playerZ);
                if ((Mth.floor(nx) >> 4) != (Mth.floor(playerX) >> 4)
                    || (Mth.floor(nz) >> 4) != (Mth.floor(playerZ) >> 4)) {
                    pacer.wake();
                } else if ((Mth.floor(ny) >> 4) != (Mth.floor(playerY) >> 4)) {
                    triggerVerticalUndergroundScan(nx, ny, nz);
                }
                playerX = nx;
                playerY = ny;
                playerZ = nz;
            }
        } else if (msg instanceof ServerboundPongPacket pong && pacer.link.acknowledge(pong.getId())) {
            pacer.wake();
            return;
        } else if (farPlayers.isReplicaInteraction(msg)) {
            return;
        } else if (msg instanceof ServerboundMoveVehiclePacket vehicle) {
            var vpos = PacketAccess.vehiclePosition(vehicle);
            if (vpos != null) {
                if ((Mth.floor(vpos.x) >> 4) != (Mth.floor(playerX) >> 4)
                    || (Mth.floor(vpos.z) >> 4) != (Mth.floor(playerZ) >> 4)) {
                    pacer.wake();
                } else if ((Mth.floor(vpos.y) >> 4) != (Mth.floor(playerY) >> 4)) {
                    triggerVerticalUndergroundScan(vpos.x, vpos.y, vpos.z);
                }
                playerX = vpos.x;
                playerY = vpos.y;
                playerZ = vpos.z;
            }
        } else if (msg instanceof ServerboundClientInformationPacket info && info.information().viewDistance() >= 2) {
            client = info.information().viewDistance();
            pacer.wake();
        } else if (msg.getClass() == FarPlayerPackets.INBOUND_SWING_CLASS) {
            UUID uuid = playerUuid;
            if (uuid != null && plugin.settings.farPlayers().enabled()) {
                plugin.farPlayers.recordSwing(uuid, FarPlayerPackets.isInboundSwingOffHand(msg));
            }
        }
        ctx.fireChannelRead(msg);
    }

    @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof Packet<?>)) {
            ctx.write(msg, promise);
            return;
        }
        Object out = msg instanceof ClientboundBundlePacket bundle ? observeBundle(ctx, bundle) : observe(ctx, msg);
        if (out == null) {
            promise.trySuccess();
            return;
        }
        ctx.write(out, promise);
    }

    private Object observeBundle(ChannelHandlerContext ctx, ClientboundBundlePacket bundle) {
        ArrayList<Packet<? super ClientGamePacketListener>> kept = null;
        int index = 0;
        for (var sub : bundle.subPackets()) {
            Object out = observe(ctx, sub);
            if (kept == null) {
                if (out != sub) {
                    kept = new ArrayList<>();
                    int i = 0;
                    for (var prev : bundle.subPackets()) {
                        if (i++ == index) break;
                        kept.add(prev);
                    }
                    appendBundleOutput(kept, out);
                }
            } else {
                appendBundleOutput(kept, out);
            }
            index++;
        }
        if (kept == null) return bundle;
        return kept.isEmpty() ? null : new ClientboundBundlePacket(kept);
    }

    @SuppressWarnings("unchecked")
    private static void appendBundleOutput(List<Packet<? super ClientGamePacketListener>> kept, Object out) {
        if (out instanceof ClientboundBundlePacket inner) {
            for (var p : inner.subPackets()) kept.add(p);
        } else if (out instanceof Packet<?> packet) {
            kept.add((Packet<? super ClientGamePacketListener>) packet);
        }
    }

    private Object observe(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof ClientboundAddEntityPacket add) {
            var remove = farPlayers.onOutboundAddEntity(add);
            if (remove != null) return FarPlayerPackets.bundle(List.of(remove, add));
        } else if (msg instanceof ClientboundRemoveEntitiesPacket remove) {
            farPlayers.onOutboundRemoveEntities(remove);

        } else if (msg instanceof ClientboundBlockUpdatePacket update) {
            var bp = update.getPos();
            pacer.notifyBlockChange(bp.getX(), bp.getY(), bp.getZ(), update.getBlockState());
        } else if (msg instanceof ClientboundSectionBlocksUpdatePacket update) {
            var section = PacketAccess.sectionPos(update);
            if (section != null) {
                pacer.notifySectionChange(section.x(), section.z(), section.y(),
                    PacketAccess.sectionPositions(update), PacketAccess.sectionStates(update));
            }
        } else if (msg instanceof ClientboundLevelChunkWithLightPacket chunk) {
            long pos = PacketAccess.key(chunk);
            int status = pacer.view.onNativeChunk(pos);
            if (status == ChunkView.NATIVE_SUPPRESSED) {
                if (inNativeBatch) suppressedInBatch++;
                plugin.suppressedPromotions.increment();
                return null;
            }
            if (status == ChunkView.NATIVE_REPLACED) pacer.notifyRefresh(pos, true);
        } else if (msg instanceof ClientboundForgetLevelChunkPacket forget) {
            if (pacer.view.forget(forget.pos().pack())) return null;
        } else if (msg instanceof ClientboundChunkBatchStartPacket) {
            inNativeBatch = true;
            suppressedInBatch = 0;
        } else if (msg instanceof ClientboundChunkBatchFinishedPacket finished) {
            inNativeBatch = false;
            int suppressed = suppressedInBatch;
            suppressedInBatch = 0;
            if (suppressed > 0) return new ClientboundChunkBatchFinishedPacket(Math.max(0, finished.batchSize() - suppressed));
        } else if (msg instanceof ClientboundPlayerPositionPacket posPkt) {
            var pos = posPkt.change().position();
            var rel = posPkt.relatives();
            playerX = rel.contains(Relative.X) ? playerX + pos.x : pos.x;
            playerY = rel.contains(Relative.Y) ? playerY + pos.y : pos.y;
            playerZ = rel.contains(Relative.Z) ? playerZ + pos.z : pos.z;
            pacer.wake();
        } else if (msg instanceof ClientboundSetChunkCacheCenterPacket update) {
            center = update;
            pacer.wake();
        } else if (msg instanceof ClientboundSetChunkCacheRadiusPacket update) {
            nativeRadius = update.getRadius();
            recomputeFarMinDist();
            advertised = advertisedRadius(nativeRadius, target);
            pacer.wake();
            if (advertised != nativeRadius) msg = new ClientboundSetChunkCacheRadiusPacket(advertised);
        } else if (msg instanceof ClientboundPlayerInfoUpdatePacket info) {
            farPlayers.onOutboundPlayerInfoUpdate(info);
        } else if (msg instanceof ClientboundPlayerInfoRemovePacket remove) {
            farPlayers.onOutboundPlayerInfoRemove(ctx, remove);
        } else if (msg instanceof ClientboundRespawnPacket respawn) {
            ResourceKey<Level> nextDimension = respawn.commonPlayerSpawnInfo().dimension();
            boolean dimensionChanged = isDimensionChange(networkDimension, nextDimension);
            networkDimension = nextDimension;
            center = null;
            inNativeBatch = false;
            suppressedInBatch = 0;
            // Same-dimension respawn keeps the client's ClientLevel chunk cache intact,
            // so explicitly unload horizon-owned chunks instead of silently dropping state.
            pacer.reset(ctx, dimensionChanged);
            farPlayers.reset(ctx, dimensionChanged, false);
            target = advertised = 0;
        } else if (msg instanceof ClientboundStartConfigurationPacket) {
            networkDimension = null;
            center = null;
            inNativeBatch = false;
            suppressedInBatch = 0;
            pacer.reset(ctx, true);
            farPlayers.reset(ctx, true, true);
            target = advertised = 0;
        } else if (msg instanceof ClientboundLoginPacket login) {
            selfEntityId = login.playerId();
            networkDimension = login.commonPlayerSpawnInfo().dimension();
            nativeRadius = advertised = login.chunkRadius();
            recomputeFarMinDist();
            if (plugin.enabledDimension(networkDimension)) {
                target = Math.min(plugin.settings.distance(), client);
                int want = advertisedRadius(nativeRadius, target);
                if (want > nativeRadius) {
                    try {
                        msg = PacketAccess.radius(login, want);
                        advertised = want;
                    } catch (ReflectiveOperationException e) {
                        plugin.getLogger().warning("Using post-login radius update: " + e);
                    }
                }
            }
        } else if (msg.getClass() == FarPlayerPackets.OUTBOUND_SWING_CLASS && selfEntityId >= 0) {
            int swingHand = FarPlayerPackets.outboundSelfSwingHand(msg, selfEntityId);
            if (swingHand >= 0) {
                UUID uuid = playerUuid;
                if (uuid != null && plugin.settings.farPlayers().enabled()) {
                    plugin.farPlayers.recordSwing(uuid, swingHand == 1);
                }
            }
        }
        return msg;
    }

    public void tick(ChunkSource source, int x, int z, int horizon, int vanilla, double moveDx, double moveDz) {
        if (context.isRemoved()) return;
        if (nativeRadius <= 0) nativeRadius = vanilla;
        target = source == null ? 0 : horizon;
        int radius = advertisedRadius(nativeRadius, target);
        if (advertised != radius) {
            context.writeAndFlush(new ClientboundSetChunkCacheRadiusPacket(radius));
            advertised = radius;
        }
        // Player coordinates may advance before the client receives its new cache center.
        pacer.tick(context, source, center == null ? x : center.getX(), center == null ? z : center.getZ(), Mth.floor(playerX), Mth.floor(playerY), Mth.floor(playerZ), target, nativeRadius, moveDx, moveDz, farPlayers);
    }

    private void recomputeFarMinDist() {
        if (farTrackingRange < 0) return;
        int radius = nativeRadius > 0 ? nativeRadius : farFallbackRadius;
        farMinDistSq = FarPlayerTracker.effectiveMinDistSq(farTrackingRange, radius);
    }

    public void updateFarTrackingRange(int playerTrackingRange, int vanillaChunks) {
        farTrackingRange = playerTrackingRange;
        farFallbackRadius = vanillaChunks;
        recomputeFarMinDist();
    }

    public void tickFarPlayers(FarPlayerIndex index, UUID viewerUuid, UUID worldUid,
                        double vx, double vz, int horizonChunks, long tick, Settings.FarPlayers config) {
        int horizonBlocks = horizonChunks <= 0 ? 0 : horizonChunks << 4;
        farPlayers.sync(context, index, viewerUuid, worldUid, vx, vz, horizonBlocks, farMinDistSq, pacer.chunkLoaded, tick, config);
    }

    public void setFarPlayerHidden(UUID targetUuid, boolean hidden) {
        if (!hidden) {
            farPlayers.setHidden(targetUuid, false);
            return;
        }
        farPlayers.setHidden(targetUuid, true);
        if (farPlayers.activeCount() == 0) return;
        var ctx = context;
        if (ctx != null && !ctx.isRemoved()) {
            ctx.executor().execute(() -> {
                if (!ctx.isRemoved()) farPlayers.despawnIfHidden(ctx, targetUuid);
            });
        }
    }

    public void teleport() {
        pacer.reset(context, false);
        context.flush();
    }

    public void resetFarPlayers() {
        if (context == null || context.isRemoved()) return;
        farPlayers.despawnReplicas(context);
    }

    public StatsFormatter.PlayerSnapshot snapshot(String name) {
        var ctx = context;
        boolean writable = ctx != null && !ctx.isRemoved() && ctx.channel().isWritable();
        return new StatsFormatter.PlayerSnapshot(
            name,
            pacer.worldName(),
            target,
            nativeRadius,
            client,
            pacer.statSent(),
            pacer.statQueue(),
            pacer.statRefresh(),
            farPlayers.activeCount(),
            pacer.pathMode(),
            pacer.link.window(),
            pacer.link.outstanding(),
            pacer.link.minRttMillis(),
            pacer.link.inFallback(),
            writable
        );
    }

    public void detach() {
        if (context.isRemoved()) return;
        removeFlushConsolidation(context.pipeline());
        farPlayers.reset(context, false, true);
        teleport();
        if (nativeRadius > 0 && nativeRadius != advertised)
            context.writeAndFlush(new ClientboundSetChunkCacheRadiusPacket(nativeRadius));
        context.pipeline().remove(this);
    }
}
