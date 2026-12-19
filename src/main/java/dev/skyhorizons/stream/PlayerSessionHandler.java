package dev.skyhorizons.stream;

import dev.skyhorizons.chunk.WorldChunkService;
import dev.skyhorizons.core.ChunkSpiral;
import dev.skyhorizons.core.MetricsSnapshot;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.nms.NmsBridge;
import dev.skyhorizons.nms.NmsTransport;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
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
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Netty {@link ChannelDuplexHandler} managing a player's horizon session lifecycle,
 * O(1) {@link ClassValue}-dispatched packet interception, and optional {@link PacketObserver} delegation.
 */
public final class PlayerSessionHandler extends ChannelDuplexHandler {
    public static final String NAME = "skyhorizons";
    private static final String FLUSH_NAME = "skyhorizons_flush";
    private static final long DEEP_UNDERGROUND_DEBOUNCE_NS = 2_000_000_000L;
    private static final int UNDERGROUND_ENTER_DEPTH = 16;
    private static final int UNDERGROUND_EXIT_DEPTH = 12;

    // O(1) per-class dispatch tags: 0 = pass-through (~95% of all MC packets exit in 1 branch).
    private static final int IN_PASS = 0, IN_MOVE = 1, IN_PONG = 2, IN_VEHICLE = 3, IN_CLIENT_INFO = 4, IN_OBSERVER = 5, IN_CHUNK_BATCH = 6;
    private static final int OUT_PASS = 0, OUT_OBSERVER = -1;
    private static final int OUT_BLOCK = 1, OUT_SECTION = 2, OUT_CHUNK = 3, OUT_FORGET = 4,
        OUT_BATCH_START = 5, OUT_BATCH_END = 6, OUT_POS = 7, OUT_CENTER = 8,
        OUT_RADIUS = 9, OUT_RESPAWN = 10, OUT_CONFIG = 11, OUT_LOGIN = 12;

    private static final ClassValue<Integer> INBOUND_TAG = new ClassValue<>() {
        @Override protected Integer computeValue(Class<?> c) {
            if (ServerboundMovePlayerPacket.class.isAssignableFrom(c)) return IN_MOVE;
            if (ServerboundPongPacket.class.isAssignableFrom(c)) return IN_PONG;
            if (ServerboundMoveVehiclePacket.class.isAssignableFrom(c)) return IN_VEHICLE;
            if (ServerboundClientInformationPacket.class.isAssignableFrom(c)) return IN_CLIENT_INFO;
            if (ServerboundChunkBatchReceivedPacket.class.isAssignableFrom(c)) return IN_CHUNK_BATCH;
            if (ServerboundInteractPacket.class.isAssignableFrom(c)
                || ServerboundAttackPacket.class.isAssignableFrom(c)
                || c == NmsBridge.INBOUND_SWING_CLASS) return IN_OBSERVER;
            return IN_PASS;
        }
    };

    private static final ClassValue<Integer> OUTBOUND_TAG = new ClassValue<>() {
        @Override protected Integer computeValue(Class<?> c) {
            if (ClientboundBlockUpdatePacket.class.isAssignableFrom(c)) return OUT_BLOCK;
            if (ClientboundSectionBlocksUpdatePacket.class.isAssignableFrom(c)) return OUT_SECTION;
            if (ClientboundLevelChunkWithLightPacket.class.isAssignableFrom(c)) return OUT_CHUNK;
            if (ClientboundForgetLevelChunkPacket.class.isAssignableFrom(c)) return OUT_FORGET;
            if (ClientboundChunkBatchStartPacket.class.isAssignableFrom(c)) return OUT_BATCH_START;
            if (ClientboundChunkBatchFinishedPacket.class.isAssignableFrom(c)) return OUT_BATCH_END;
            if (ClientboundPlayerPositionPacket.class.isAssignableFrom(c)) return OUT_POS;
            if (ClientboundSetChunkCacheCenterPacket.class.isAssignableFrom(c)) return OUT_CENTER;
            if (ClientboundSetChunkCacheRadiusPacket.class.isAssignableFrom(c)) return OUT_RADIUS;
            if (ClientboundRespawnPacket.class.isAssignableFrom(c)) return OUT_RESPAWN;
            if (ClientboundStartConfigurationPacket.class.isAssignableFrom(c)) return OUT_CONFIG;
            if (ClientboundLoginPacket.class.isAssignableFrom(c)) return OUT_LOGIN;
            if (ClientboundAddEntityPacket.class.isAssignableFrom(c)
                || ClientboundRemoveEntitiesPacket.class.isAssignableFrom(c)
                || ClientboundPlayerInfoUpdatePacket.class.isAssignableFrom(c)
                || ClientboundPlayerInfoRemovePacket.class.isAssignableFrom(c)
                || c == NmsBridge.OUTBOUND_SWING_CLASS) return OUT_OBSERVER;
            return OUT_PASS;
        }
    };

    public record SessionDeps(
        HorizonStreamer.SharedDeps streamerDeps,
        Supplier<PluginConfig> config,
        BooleanSupplier isStopped,
        Function<ServerLevel, WorldChunkService> worldLookup,
        Predicate<ResourceKey<Level>> enabledDimension,
        LongAdder suppressedPromotions,
        Logger logger
    ) {}

    private final SessionDeps deps;
    private final HorizonStreamer streamer;
    private final PacketObserver observer;

    private volatile int nativeRadius, advertised, target, client = 96;
    private ResourceKey<Level> networkDimension;
    private ChannelHandlerContext context;
    private ClientboundSetChunkCacheCenterPacket center;
    private FlushConsolidationHandler flushConsolidation;
    private boolean inNativeBatch;
    private int suppressedInBatch;

    private volatile UUID playerUuid;
    private volatile int selfEntityId = -1;
    private volatile ServerLevel sessionLevel;
    private volatile WorldChunkService sessionSource;
    private volatile UUID sessionWorldUid;
    private volatile int permittedDistance, vanillaSendDistance = 2;
    private double playerX, playerY = 64.0, playerZ, lastTickX, lastTickZ;
    private int playerChunkX, playerChunkY = 4, playerChunkZ;
    private boolean hasLastTickPos;
    private boolean deepUnderground;
    private long undergroundSinceNs;
    private WorldChunkService lastTickSource;
    private long tickCounter;
    private ScheduledFuture<?> nettyTickTask;

    public PlayerSessionHandler(SessionDeps deps, PacketObserver observer) {
        this.deps = deps;
        this.streamer = new HorizonStreamer(deps.streamerDeps());
        this.observer = observer;
    }

    public PacketObserver observer() { return observer; }
    static boolean isDimensionChange(ResourceKey<Level> current, ResourceKey<Level> next) {
        return current == null || !current.equals(next);
    }

    public static int advertisedRadius(int nativeRad, int horizonTarget) {
        if (horizonTarget <= nativeRad) return nativeRad;
        return Math.min(ChunkSpiral.MAX_RADIUS + ChunkSpiral.UNLOAD_MARGIN, horizonTarget + ChunkSpiral.UNLOAD_MARGIN);
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        context = ctx;
        streamer.bindDeltaSink(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        cancelNettyTick();
        removeFlushConsolidation(ctx.pipeline());
        streamer.reset(ctx, true);
        if (observer != null) observer.onReset(ctx, true, true);
    }

    private void removeFlushConsolidation(ChannelPipeline pipeline) {
        if (flushConsolidation != null) {
            if (pipeline.context(flushConsolidation) != null) pipeline.remove(flushConsolidation);
            flushConsolidation = null;
        }
    }

    private void cancelNettyTick() {
        var task = nettyTickTask;
        if (task != null) { task.cancel(false); nettyTickTask = null; }
    }

    public void bindSession(
        UUID uuid, int entityId, ServerLevel level, WorldChunkService source,
        double x, double y, double z, int permittedDist, int vanillaDist
    ) {
        if (context == null || context.isRemoved()) return;
        this.playerUuid = uuid;
        this.selfEntityId = entityId;
        applyWorldState(level, source, x, y, z, permittedDist, vanillaDist, true);
        this.lastTickX = x;
        this.lastTickZ = z;
        this.tickCounter = Math.floorMod(uuid.hashCode(), 5);
        if (nettyTickTask == null) {
            nettyTickTask = context.executor().scheduleAtFixedRate(this::nettyTick, 50L, 50L, TimeUnit.MILLISECONDS);
        }
        nettyTick();
    }

    public void updateSessionWorld(
        ServerLevel level, WorldChunkService source,
        double x, double y, double z, int permittedDist, int vanillaDist
    ) {
        if (context == null || context.isRemoved()) return;
        applyWorldState(level, source, x, y, z, permittedDist, vanillaDist, false);
    }

    private void applyWorldState(
        ServerLevel level, WorldChunkService source,
        double x, double y, double z, int permittedDist, int vanillaDist, boolean hasLast
    ) {
        this.sessionLevel = level;
        this.sessionSource = source;
        this.sessionWorldUid = level != null ? level.uuid : null;
        this.permittedDistance = permittedDist;
        this.vanillaSendDistance = Math.max(2, vanillaDist);
        setPlayerPosition(x, y, z);
        this.deepUnderground = false;
        this.undergroundSinceNs = 0L;
        this.hasLastTickPos = hasLast;
        this.lastTickSource = source;
        streamer.wake();
    }

    private void setPlayerPosition(double x, double y, double z) {
        this.playerX = x;
        this.playerY = y;
        this.playerZ = z;
        this.playerChunkX = Mth.floor(x) >> 4;
        this.playerChunkY = Mth.floor(y) >> 4;
        this.playerChunkZ = Mth.floor(z) >> 4;
    }

    public void updateSessionPermission(int permittedDist, int vanillaDist) {
        this.permittedDistance = permittedDist;
        this.vanillaSendDistance = Math.max(2, vanillaDist);
        streamer.wake();
    }

    public void joined() {
        streamer.direct = NmsTransport.DirectBinding.bind(context);
        if (context != null && context.channel() instanceof SocketChannel && flushConsolidation == null) {
            var pipeline = context.pipeline();
            if (pipeline.get(FLUSH_NAME) == null) {
                flushConsolidation = new FlushConsolidationHandler(256, true);
                pipeline.addFirst(FLUSH_NAME, flushConsolidation);
            }
        }
    }

    public void updateRate(long rate) { streamer.updateRate(rate); }
    public boolean isRemoved() { var ctx = context; return ctx != null && ctx.isRemoved(); }
    public int statQueue() { return streamer.statQueue(); }
    public boolean isCongested() { return streamer.link.inFallback(); }
    public ChannelHandlerContext context() { return context; }

    public void detach() {
        var ctx = context;
        if (ctx == null || ctx.isRemoved()) return;
        removeFlushConsolidation(ctx.pipeline());
        if (observer != null) observer.onReset(ctx, false, true);
        streamer.reset(ctx, false);
        ctx.flush();
        if (nativeRadius > 0 && nativeRadius != advertised) {
            ctx.writeAndFlush(new ClientboundSetChunkCacheRadiusPacket(nativeRadius));
        }
        if (ctx.pipeline().get(NAME) != null) ctx.pipeline().remove(NAME);
    }

    public void teleport() {
        if (context == null || context.isRemoved()) return;
        streamer.reset(context, false);
        context.flush();
    }

    public void resetObserver() {
        if (context != null && !context.isRemoved() && observer != null) observer.onDespawnReplicas(context);
    }

    public void setFarPlayerHidden(UUID target, boolean hidden) {
        if (context != null && !context.isRemoved() && observer != null) observer.setHidden(context, target, hidden);
    }

    private void nettyTick() {
        var ctx = context;
        if (ctx == null || ctx.isRemoved() || !ctx.channel().isActive() || deps.isStopped().getAsBoolean()) {
            cancelNettyTick();
            return;
        }
        UUID uuid = playerUuid;
        if (uuid == null) return;

        WorldChunkService src = sessionSource;
        ServerLevel lvl = sessionLevel;
        if (lvl != null && (src == null || src.closed)) {
            src = deps.worldLookup().apply(lvl);
            sessionSource = src;
        }
        int vanilla = nativeRadius > 0 ? nativeRadius : vanillaSendDistance;
        int horizonTarget = Math.min(permittedDistance, Math.max(2, client));
        int cx = center != null ? center.getX() : playerChunkX;
        int cz = center != null ? center.getZ() : playerChunkZ;
        if (undergroundSinceNs != 0L && !deepUnderground) {
            refreshUndergroundState(lvl, playerX, playerY, playerZ);
        }
        boolean underground = deepUnderground;

        if (!streamer.canSkipTick(src, cx, cz, src == null ? 0 : horizonTarget, vanilla, underground)) {
            double moveDx = (!hasLastTickPos || src != lastTickSource) ? 0.0 : (playerX - lastTickX);
            double moveDz = (!hasLastTickPos || src != lastTickSource) ? 0.0 : (playerZ - lastTickZ);
            lastTickX = playerX;
            lastTickZ = playerZ;
            hasLastTickPos = true;
            lastTickSource = src;
            if (!ctx.isRemoved()) {
                if (nativeRadius <= 0) nativeRadius = vanilla;
                target = src == null ? 0 : horizonTarget;
                int radius = advertisedRadius(nativeRadius, target);
                if (advertised != radius) {
                    ctx.writeAndFlush(new ClientboundSetChunkCacheRadiusPacket(radius));
                    advertised = radius;
                    if (ctx.isRemoved()) return;
                }
                streamer.tick(ctx, src, cx, cz, target, nativeRadius, underground, moveDx, moveDz, observer);
            }
        }

        long tick = ++tickCounter;
        if (observer != null) {
            observer.onTick(ctx, uuid, src == null ? null : sessionWorldUid, playerX, playerZ,
                horizonTarget, src != null ? src.playerTrackingRange : 0, vanilla, streamer.chunkLoaded, tick);
        }
    }

    private void updatePosition(double nx, double ny, double nz) {
        int ncx = Mth.floor(nx) >> 4, ncy = Mth.floor(ny) >> 4, ncz = Mth.floor(nz) >> 4;
        boolean movedChunk = ncx != playerChunkX || ncz != playerChunkZ;
        boolean movedSection = movedChunk || ncy != playerChunkY;
        playerX = nx; playerY = ny; playerZ = nz;
        playerChunkX = ncx; playerChunkY = ncy; playerChunkZ = ncz;
        if (movedChunk) streamer.wake();
        if (movedSection) refreshUndergroundState(sessionLevel, nx, ny, nz);
    }

    /**
     * Lock-free O(1) deep-underground detection (Overworld-like dimensions only):
     * enters deep-underground curtain mode after 2s with {@code skyLight == 0} and {@code eyeY < surfaceY - 16},
     * and wakes immediately with 0 latency as soon as skylight is visible or {@code eyeY >= surfaceY - 12}.
     */
    private void refreshUndergroundState(ServerLevel lvl, double x, double y, double z) {
        if (lvl == null || !lvl.dimensionType().hasSkyLight() || lvl.dimensionType().hasCeiling()) {
            clearUndergroundState();
            return;
        }
        int bx = Mth.floor(x), bz = Mth.floor(z);
        int eyeY = Mth.floor(y + 1.62);
        LevelChunk self = NmsBridge.INSTANCE.getFullChunkIfLoaded(lvl, bx >> 4, bz >> 4);
        if (self == null) return;
        int surfaceY = self.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx & 15, bz & 15);
        int depth = deepUnderground ? UNDERGROUND_EXIT_DEPTH : UNDERGROUND_ENTER_DEPTH;
        if (eyeY >= surfaceY - depth || sampleEyeSkyLight(self, lvl, bx & 15, eyeY, bz & 15) > 0) {
            clearUndergroundState();
            return;
        }
        if (!deepUnderground) {
            long now = System.nanoTime();
            if (undergroundSinceNs == 0L) {
                undergroundSinceNs = now;
            } else if (now - undergroundSinceNs >= DEEP_UNDERGROUND_DEBOUNCE_NS) {
                deepUnderground = true;
            }
        }
    }

    private static int sampleEyeSkyLight(LevelChunk chunk, ServerLevel lvl, int lx, int eyeY, int lz) {
        var sky = NmsBridge.INSTANCE.skyNibbles(chunk);
        if (sky == null) return 0;
        int si = (eyeY >> 4) - lvl.getMinSectionY() + 1;
        if (si < 0) return 0;
        if (si >= sky.length) return 15;
        var swmr = sky[si];
        if (swmr == null || swmr.isNullNibbleVisible() || swmr.isHiddenVisible()) return 0;
        return swmr.getVisible(lx, eyeY & 15, lz);
    }

    private void clearUndergroundState() {
        undergroundSinceNs = 0L;
        if (deepUnderground) {
            deepUnderground = false;
            streamer.wake();
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (!ctx.isRemoved() && ctx.channel().isWritable()) {
            streamer.wake();
            streamer.fastDrain(ctx);
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        int tag = INBOUND_TAG.get(msg.getClass());
        if (tag == IN_PASS) { ctx.fireChannelRead(msg); return; }
        switch (tag) {
            case IN_MOVE -> {
                var move = (ServerboundMovePlayerPacket) msg;
                if (move.hasPosition()) updatePosition(move.getX(playerX), move.getY(playerY), move.getZ(playerZ));
            }
            case IN_PONG -> {
                if (streamer.link.acknowledge(((ServerboundPongPacket) msg).getId())) {
                    streamer.wake();
                    streamer.fastDrain(ctx);
                    return;
                }
            }
            case IN_OBSERVER -> {
                if (observer != null && observer.onInbound(ctx, msg, playerUuid)) return;
            }
            case IN_VEHICLE -> {
                var vpos = NmsBridge.INSTANCE.vehiclePosition((ServerboundMoveVehiclePacket) msg);
                if (vpos != null) updatePosition(vpos.x, vpos.y, vpos.z);
            }
            case IN_CLIENT_INFO -> {
                int vd = ((ServerboundClientInformationPacket) msg).information().viewDistance();
                if (vd >= 2) { client = vd; streamer.wake(); }
            }
            case IN_CHUNK_BATCH -> {
                streamer.onClientBatchDesired(((ServerboundChunkBatchReceivedPacket) msg).desiredChunksPerTick());
            }
        }
        ctx.fireChannelRead(msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof Packet<?>)) { ctx.write(msg, promise); return; }
        Object out = msg instanceof ClientboundBundlePacket bundle ? observeBundle(ctx, bundle) : observe(ctx, msg);
        if (out == null) { promise.trySuccess(); return; }
        ctx.write(out, promise);
    }

    @SuppressWarnings("unchecked")
    private Object observeBundle(ChannelHandlerContext ctx, ClientboundBundlePacket bundle) {
        ArrayList<Packet<? super ClientGamePacketListener>> kept = null;
        int index = 0;
        for (var sub : bundle.subPackets()) {
            Object out = observe(ctx, sub);
            if (kept == null && out != sub) {
                kept = new ArrayList<>();
                int i = 0;
                for (var prev : bundle.subPackets()) {
                    if (i++ == index) break;
                    kept.add(prev);
                }
            }
            if (kept != null) {
                if (out instanceof ClientboundBundlePacket inner) for (var p : inner.subPackets()) kept.add(p);
                else if (out instanceof Packet<?> packet) kept.add((Packet<? super ClientGamePacketListener>) packet);
            }
            index++;
        }
        return kept == null ? bundle : (kept.isEmpty() ? null : new ClientboundBundlePacket(kept));
    }

    private void resetNetworkSession(ChannelHandlerContext ctx, ResourceKey<Level> nextDim, boolean dimChanged, boolean fullReset) {
        networkDimension = nextDim;
        center = null;
        inNativeBatch = false;
        suppressedInBatch = 0;
        streamer.reset(ctx, dimChanged);
        if (observer != null) observer.onReset(ctx, dimChanged, fullReset);
        target = advertised = 0;
    }

    private Object observe(ChannelHandlerContext ctx, Object msg) {
        int tag = OUTBOUND_TAG.get(msg.getClass());
        if (tag == OUT_PASS) return msg;
        if (tag == OUT_OBSERVER) return observer != null ? observer.onOutbound(ctx, msg, playerUuid, selfEntityId) : msg;
        switch (tag) {
            case OUT_BLOCK -> {
                var update = (ClientboundBlockUpdatePacket) msg;
                var bp = update.getPos();
                streamer.notifyBlockChange(bp.getX(), bp.getY(), bp.getZ(), update.getBlockState());
            }
            case OUT_SECTION -> {
                var update = (ClientboundSectionBlocksUpdatePacket) msg;
                var section = NmsTransport.sectionPos(update);
                if (section != null) {
                    streamer.notifySectionChange(section.x(), section.z(), section.y(),
                        NmsTransport.sectionPositions(update), NmsTransport.sectionStates(update));
                }
            }
            case OUT_CHUNK -> {
                long pos = NmsBridge.INSTANCE.chunkKey((ClientboundLevelChunkWithLightPacket) msg);
                int status = streamer.view.onNativeChunk(pos);
                if (status == ChunkView.NATIVE_SUPPRESSED) {
                    if (inNativeBatch) suppressedInBatch++;
                    deps.suppressedPromotions().increment();
                    return null;
                }
                if (status == ChunkView.NATIVE_REPLACED) streamer.notifyRefresh(pos, true);
            }
            case OUT_FORGET -> {
                if (streamer.view.forget(((ClientboundForgetLevelChunkPacket) msg).pos().pack())) return null;
            }
            case OUT_BATCH_START -> {
                inNativeBatch = true;
                suppressedInBatch = 0;
            }
            case OUT_BATCH_END -> {
                inNativeBatch = false;
                int suppressed = suppressedInBatch;
                suppressedInBatch = 0;
                if (suppressed > 0) return new ClientboundChunkBatchFinishedPacket(
                    Math.max(0, ((ClientboundChunkBatchFinishedPacket) msg).batchSize() - suppressed));
            }
            case OUT_POS -> {
                var posPkt = (ClientboundPlayerPositionPacket) msg;
                var pos = posPkt.change().position();
                var rel = posPkt.relatives();
                setPlayerPosition(
                    rel.contains(Relative.X) ? playerX + pos.x : pos.x,
                    rel.contains(Relative.Y) ? playerY + pos.y : pos.y,
                    rel.contains(Relative.Z) ? playerZ + pos.z : pos.z);
                streamer.wake();
            }
            case OUT_CENTER -> {
                center = (ClientboundSetChunkCacheCenterPacket) msg;
                streamer.wake();
            }
            case OUT_RADIUS -> {
                nativeRadius = ((ClientboundSetChunkCacheRadiusPacket) msg).getRadius();
                advertised = advertisedRadius(nativeRadius, target);
                streamer.wake();
                if (advertised != nativeRadius) return new ClientboundSetChunkCacheRadiusPacket(advertised);
            }
            case OUT_RESPAWN -> {
                ResourceKey<Level> next = ((ClientboundRespawnPacket) msg).commonPlayerSpawnInfo().dimension();
                resetNetworkSession(ctx, next, isDimensionChange(networkDimension, next), false);
            }
            case OUT_CONFIG -> resetNetworkSession(ctx, null, true, true);
            case OUT_LOGIN -> {
                var login = (ClientboundLoginPacket) msg;
                selfEntityId = login.playerId();
                networkDimension = login.commonPlayerSpawnInfo().dimension();
                nativeRadius = advertised = login.chunkRadius();
                if (deps.enabledDimension().test(networkDimension)) {
                    target = Math.min(deps.config().get().distance(), client);
                    int want = advertisedRadius(nativeRadius, target);
                    if (want > nativeRadius) {
                        msg = NmsBridge.INSTANCE.withRadius(login, want);
                        advertised = want;
                    }
                }
            }
        }
        return msg;
    }

    public MetricsSnapshot.PlayerSnapshot snapshot(String name) {
        var ctx = context;
        boolean writable = ctx != null && !ctx.isRemoved() && ctx.channel().isWritable();
        return new MetricsSnapshot.PlayerSnapshot(
            name, streamer.worldName(), target, nativeRadius, client,
            streamer.statSent(), streamer.statQueue(), streamer.statRefresh(),
            streamer.link.window(), streamer.link.outstanding(),
            streamer.link.minRttMillis(), streamer.link.inFallback(),
            streamer.pathMode(), observer != null ? observer.activeCount() : 0, writable);
    }
}
