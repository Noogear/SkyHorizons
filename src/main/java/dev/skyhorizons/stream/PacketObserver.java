package dev.skyhorizons.stream;

import io.netty.channel.ChannelHandlerContext;

import java.util.UUID;
import java.util.function.LongPredicate;

/**
 * Clean SPI decoupling L6 {@link PlayerSessionHandler} from L7 {@code farplayer}
 * and other optional per-session packet observers.
 */
public interface PacketObserver {
    /** Return {@code true} to consume/swallow the inbound packet. */
    default boolean onInbound(ChannelHandlerContext ctx, Object msg, UUID playerUuid) { return false; }

    /** Return {@code msg} unchanged, a replacement/bundled packet, or {@code null} to drop. */
    default Object onOutbound(ChannelHandlerContext ctx, Object msg, UUID playerUuid, int selfEntityId) { return msg; }

    /** Periodic tick invoked on the connection's Netty EventLoop (50ms). */
    default void onTick(ChannelHandlerContext ctx, UUID playerUuid, UUID worldUid,
                        double x, double z, int horizonChunks, int trackingRange, int nativeRadius,
                        LongPredicate chunkLoaded, long tick) {}

    /** Called when horizon chunks are unloaded so observers can evict dependent state. */
    default void onChunksUnloaded(ChannelHandlerContext ctx, LongPredicate chunkLoaded) {}

    /** Called on dimension change, respawn, configuration phase, or handler removal. */
    default void onReset(ChannelHandlerContext ctx, boolean dimensionChanged, boolean clearTabInfo) {}

    /** Despawns active replicas while preserving native player tracking state (e.g., on config reload). */
    default void onDespawnReplicas(ChannelHandlerContext ctx) {}

    /** Marks a target player as hidden or visible to this viewer (e.g., Vanish / hideEntity). */
    default void setHidden(ChannelHandlerContext ctx, UUID targetUuid, boolean hidden) {}

    /** Count of active secondary replicas/entities for stats display. */
    default int activeCount() { return 0; }
}
