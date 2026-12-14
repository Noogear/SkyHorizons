package dev.skyhorizons.stream;

import dev.skyhorizons.Settings;
import dev.skyhorizons.SkyHorizons;
import dev.skyhorizons.chunk.ChunkSource;
import dev.skyhorizons.command.StatsFormatter;
import dev.skyhorizons.farplayer.FarPlayerIndex;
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
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.UUID;

public final class NativeBridge extends ChannelDuplexHandler {
    public static final String NAME = "skyhorizons";
    private static final String FLUSH_NAME = "skyhorizons_flush";

    private final SkyHorizons plugin;
    private final HorizonPacer pacer;
    public final FarPlayerTracker farPlayers = new FarPlayerTracker();
    private volatile int nativeRadius, advertised, target, client = 96;
    private ResourceKey<Level> networkDimension;
    private ChannelHandlerContext context;
    private ClientboundSetChunkCacheCenterPacket center;
    private FlushConsolidationHandler flushConsolidation;
    private boolean inNativeBatch;
    private int suppressedInBatch;

    public NativeBridge(SkyHorizons plugin) {
        this.plugin = plugin;
        pacer = new HorizonPacer(plugin);
    }

    // Package-private test helper for verifying same-dimension vs cross-dimension respawn resets.
    static boolean isDimensionChange(ResourceKey<Level> current, ResourceKey<Level> next) {
        return current == null || !current.equals(next);
    }

    @Override public void handlerAdded(ChannelHandlerContext ctx) {
        context = ctx;
        pacer.bindDeltaSink(ctx);
    }

    @Override public void handlerRemoved(ChannelHandlerContext ctx) {
        removeFlushConsolidation(ctx.pipeline());
        pacer.reset(ctx, true);
        farPlayers.reset(ctx, true, true);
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

    public boolean canSkipTick(ChunkSource source, int x, int z, int horizon, int vanilla, long now) {
        return pacer.canSkipTick(source, center == null ? x : center.getX(), center == null ? z : center.getZ(),
            source == null ? 0 : horizon, nativeRadius > 0 ? nativeRadius : vanilla, now);
    }

    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof ServerboundPongPacket pong && pacer.link.acknowledge(pong.getId(), System.nanoTime())) {
            pacer.wake();
            return;
        }
        if (farPlayers.isReplicaInteraction(msg)) {
            return;
        }
        if (msg instanceof ServerboundClientInformationPacket info && info.information().viewDistance() >= 2) {
            client = info.information().viewDistance();
            pacer.wake();
        }
        ctx.fireChannelRead(msg);
    }

    @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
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
            Object out = needsObserve(sub) ? observe(ctx, sub) : sub;
            if (kept == null) {
                if (out != sub) {
                    kept = new ArrayList<>();
                    int i = 0;
                    for (var prev : bundle.subPackets()) {
                        if (i++ == index) break;
                        kept.add(prev);
                    }
                    if (out instanceof Packet<?> packet) {
                        @SuppressWarnings("unchecked")
                        var typed = (Packet<? super ClientGamePacketListener>) packet;
                        kept.add(typed);
                    }
                }
            } else if (out instanceof Packet<?> packet) {
                @SuppressWarnings("unchecked")
                var typed = (Packet<? super ClientGamePacketListener>) packet;
                kept.add(typed);
            }
            index++;
        }
        if (kept == null) return bundle;
        return kept.isEmpty() ? null : new ClientboundBundlePacket(kept);
    }

    private static boolean needsObserve(Object msg) {
        return msg instanceof ClientboundAddEntityPacket
            || msg instanceof ClientboundRemoveEntitiesPacket
            || msg instanceof ClientboundBlockUpdatePacket
            || msg instanceof ClientboundSectionBlocksUpdatePacket
            || msg instanceof ClientboundLevelChunkWithLightPacket
            || msg instanceof ClientboundForgetLevelChunkPacket
            || msg instanceof ClientboundChunkBatchStartPacket
            || msg instanceof ClientboundChunkBatchFinishedPacket
            || msg instanceof ClientboundSetChunkCacheCenterPacket
            || msg instanceof ClientboundSetChunkCacheRadiusPacket
            || msg instanceof ClientboundPlayerInfoUpdatePacket
            || msg instanceof ClientboundPlayerInfoRemovePacket
            || msg instanceof ClientboundRespawnPacket
            || msg instanceof ClientboundStartConfigurationPacket
            || msg instanceof ClientboundLoginPacket;
    }

    private Object observe(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof ClientboundAddEntityPacket add) {
            farPlayers.onOutboundAddEntity(ctx, add);
        } else if (msg instanceof ClientboundRemoveEntitiesPacket remove) {
            farPlayers.onOutboundRemoveEntities(remove);
        } else if (msg instanceof ClientboundBlockUpdatePacket update) {
            var bp = update.getPos();
            pacer.notifyBlockChange(bp.getX(), bp.getY(), bp.getZ());
        } else if (msg instanceof ClientboundSectionBlocksUpdatePacket update) {
            var section = PacketAccess.sectionPos(update);
            if (section != null) {
                pacer.notifySectionChange(section.x(), section.z(), section.y(), PacketAccess.sectionPositions(update));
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
        } else if (msg instanceof ClientboundSetChunkCacheCenterPacket update) {
            center = update;
            pacer.wake();
        } else if (msg instanceof ClientboundSetChunkCacheRadiusPacket update) {
            nativeRadius = update.getRadius();
            advertised = Math.max(nativeRadius, target);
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
            networkDimension = login.commonPlayerSpawnInfo().dimension();
            nativeRadius = advertised = login.chunkRadius();
            if (plugin.enabledDimension(networkDimension)) {
                target = Math.min(plugin.settings.distance(), client);
                if (target > nativeRadius) {
                    try {
                        msg = PacketAccess.radius(login, target);
                        advertised = target;
                    } catch (ReflectiveOperationException e) {
                        plugin.getLogger().warning("Using post-login radius update: " + e);
                    }
                }
            }
        }
        return msg;
    }

    public void tick(ChunkSource source, int x, int z, int horizon, int vanilla, int direction) {
        if (context.isRemoved()) return;
        if (nativeRadius <= 0) nativeRadius = vanilla;
        target = source == null ? 0 : horizon;
        int radius = Math.max(nativeRadius, target);
        if (advertised != radius) {
            context.writeAndFlush(new ClientboundSetChunkCacheRadiusPacket(radius));
            advertised = radius;
        }
        // Player coordinates may advance before the client receives its new cache center.
        pacer.tick(context, source, center == null ? x : center.getX(), center == null ? z : center.getZ(), target, nativeRadius, direction);
    }

    public void tickFarPlayers(FarPlayerIndex index, UUID viewerUuid, UUID worldUid,
                        double vx, double vz, int horizonChunks, long tick, Settings.FarPlayers config) {
        if (context == null || context.isRemoved()) return;
        int horizonBlocks = horizonChunks <= 0 ? 0 : horizonChunks << 4;
        farPlayers.sync(context, index, viewerUuid, worldUid, vx, vz, horizonBlocks, tick, config);
    }

    public void teleport() {
        pacer.reset(context, false);
        context.flush();
    }

    public void resetFarPlayers() {
        if (context == null || context.isRemoved()) return;
        farPlayers.reset(context, false, false);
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
