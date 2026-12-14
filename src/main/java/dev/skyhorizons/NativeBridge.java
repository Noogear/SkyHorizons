package dev.skyhorizons;

import io.netty.channel.*;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.game.*;

final class NativeBridge extends ChannelDuplexHandler {
    static final String NAME = "skyhorizons";
    private final SkyHorizons plugin;
    private final HorizonPacer pacer;
    private int nativeRadius, advertised, target, client = 96;
    private ChannelHandlerContext context;
    private ClientboundSetChunkCacheCenterPacket center;

    NativeBridge(SkyHorizons plugin) {
        this.plugin = plugin;
        pacer = new HorizonPacer(plugin);
    }

    @Override public void handlerAdded(ChannelHandlerContext ctx) { context = ctx; }

    @Override public void handlerRemoved(ChannelHandlerContext ctx) { pacer.reset(ctx, true); }

    void joined() {
        pacer.direct = DirectPath.bind(context);
    }

    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof ServerboundClientInformationPacket info && info.information().viewDistance() >= 2)
            client = info.information().viewDistance();
        ctx.fireChannelRead(msg);
    }

    @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (msg instanceof ClientboundLoginPacket login) {
            nativeRadius = advertised = login.chunkRadius();
            if (plugin.enabledDimension(login.commonPlayerSpawnInfo().dimension())) {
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
        } else if (msg instanceof ClientboundSetChunkCacheRadiusPacket update) {
            nativeRadius = update.getRadius();
            advertised = Math.max(nativeRadius, target);
            if (advertised != nativeRadius) msg = new ClientboundSetChunkCacheRadiusPacket(advertised);
        } else if (msg instanceof ClientboundSetChunkCacheCenterPacket update) {
            center = update;
        } else if (msg instanceof ClientboundRespawnPacket) {
            center = null;
            pacer.reset(ctx, true);
            target = advertised = 0;
        } else if (msg instanceof ClientboundLevelChunkWithLightPacket chunk) {
            pacer.view.nativeChunk(PacketAccess.key(chunk));
        } else if (msg instanceof ClientboundForgetLevelChunkPacket forget && pacer.view.forget(forget.pos().pack())) {
            promise.trySuccess();
            return;
        }
        ctx.write(msg, promise);
    }

    void tick(ChunkSource source, int x, int z, int horizon, int vanilla) {
        if (context.isRemoved()) return;
        if (nativeRadius <= 0) nativeRadius = vanilla;
        target = source == null ? 0 : horizon;
        int radius = Math.max(nativeRadius, target);
        if (advertised != radius) {
            context.writeAndFlush(new ClientboundSetChunkCacheRadiusPacket(radius));
            advertised = radius;
        }
        // Player coordinates may advance before the client receives its new cache center.
        pacer.tick(context, source, center == null ? x : center.getX(), center == null ? z : center.getZ(), target, nativeRadius);
    }

    void teleport() {
        pacer.reset(context, false);
        context.flush();
    }

    void detach() {
        if (context.isRemoved()) return;
        teleport();
        if (nativeRadius > 0 && nativeRadius != advertised)
            context.writeAndFlush(new ClientboundSetChunkCacheRadiusPacket(nativeRadius));
        context.pipeline().remove(this);
    }
}
