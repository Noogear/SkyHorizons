package dev.skyhorizons.stream;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.PatchableTemplate;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.DirtyThrottle;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.core.TokenBucket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.flush.FlushConsolidationHandler;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.*;

final class StreamAndViewTest {

    @Test
    void chunkViewTracksNativePromotionSuppressionAndEviction() {
        var view = new ChunkView();
        long pos = ChunkKeys.pack(10, -5);

        view.sent.put(pos, 12345L);
        assertTrue(view.hasChunk(pos));

        assertEquals(ChunkView.NATIVE_FORWARD, view.onNativeChunk(pos));
        assertEquals(ChunkView.NATIVE_REPLACED, view.onNativeChunk(pos));
        assertTrue(view.hasChunk(pos));
        assertFalse(view.hasDeliveredHorizon(pos));

        assertFalse(view.forget(pos));
        view.reset(true);
        assertFalse(view.hasChunk(pos));
    }

    @Test
    void linkPacerTracksWindowAndPongAck() {
        var pacer = new LinkPacer();
        int initialWindow = pacer.window();
        assertTrue(initialWindow > 0);
        assertFalse(pacer.inFallback());

        long now = 1_000_000_000L;
        pacer.sent(4096, now);
        assertEquals(4096, pacer.outstanding());

        int pingId = pacer.startProbe(now);
        assertTrue(pacer.acknowledge(pingId, now + 20_000_000L));
        assertFalse(pacer.acknowledge(pingId + 9999, now + 30_000_000L));

        pacer.reset();
        assertEquals(0, pacer.outstanding());
    }

    @Test
    void advertisedRadiusAddsUnloadMarginWhenHorizonExceedsNative() {
        assertEquals(8, PlayerSessionHandler.advertisedRadius(8, 8));
        assertEquals(8, PlayerSessionHandler.advertisedRadius(8, 4));
        assertTrue(PlayerSessionHandler.advertisedRadius(8, 32) > 32);
    }

    @Test
    void packetObserverDefaultDespawnReplicasIsNoOp() {
        PacketObserver observer = new PacketObserver() {};
        assertDoesNotThrow(() -> observer.onDespawnReplicas(null));
        assertEquals(0, observer.activeCount());
    }

    @Test
    void horizonStreamerAdaptsRealBudgetToClientBatchRate() {
        int base = 8;
        PluginConfig cfg = new PluginConfig(
            32, 4, Set.of(), PluginConfig.Strip.DEFAULT, 1, 6, 128L << 20, 60_000_000_000L,
            DirtyThrottle.Config.DEFAULT, 20, 64, PluginConfig.FarPlayers.DEFAULT,
            base, 64, 4, 8L << 20, 64L << 20, 64L << 20, 256L << 20, false,
            PluginConfig.TerrainSynthesis.DEFAULT
        );
        var deps = new HorizonStreamer.SharedDeps(
            () -> cfg, TokenBucket.shared(10_000_000L), false,
            new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder()
        );
        HorizonStreamer streamer = new HorizonStreamer(deps);

        // Before receiving any client batch telemetry, uses configured real budget
        assertEquals(base, streamer.effectiveRealBudget(cfg));

        // Client struggling (desired < configured): throttles down to client desired rate
        streamer.onClientBatchDesired(2.0f);
        assertEquals(Math.min(2, base), streamer.effectiveRealBudget(cfg));

        // Fast client (desired >> configured) on healthy link: bursts up to min(32, min(desired, configured * 4))
        streamer.onClientBatchDesired(40.0f);
        int expectedBurst = Math.min(32, Math.min(40, base * 4));
        assertEquals(expectedBurst, streamer.effectiveRealBudget(cfg));

        // Invalid values are ignored
        streamer.onClientBatchDesired(Float.NaN);
        streamer.onClientBatchDesired(-5.0f);
        assertEquals(expectedBurst, streamer.effectiveRealBudget(cfg));
    }

    @Test
    void deepUndergroundCapsNewRequestsToTwoRingCurtainWithoutShrinkingSurface() {
        assertEquals(32, HorizonStreamer.effectiveRequestRadius(32, 10, false));
        assertEquals(12, HorizonStreamer.effectiveRequestRadius(32, 10, true));
        assertEquals(11, HorizonStreamer.effectiveRequestRadius(11, 10, true));
    }

    private static HorizonStreamer newTestStreamer() {
        PluginConfig cfg = new PluginConfig(
            32, 4, Set.of(), PluginConfig.Strip.DEFAULT, 1, 6, 128L << 20, 60_000_000_000L,
            DirtyThrottle.Config.DEFAULT, 20, 64, PluginConfig.FarPlayers.DEFAULT,
            32, 64, 4, 8L << 20, 64L << 20, 64L << 20, 256L << 20, false,
            PluginConfig.TerrainSynthesis.DEFAULT
        );
        var deps = new HorizonStreamer.SharedDeps(
            () -> cfg, TokenBucket.shared(64L << 20), false,
            new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder()
        );
        return new HorizonStreamer(deps);
    }

    private static ChunkFrame directChunkFrame(int bodySize, long fingerprint) {
        byte[] payload = new byte[bodySize];
        payload[0] = (byte) Math.min(127, bodySize - 1);
        ByteBuffer direct = ByteBuffer.allocateDirect(bodySize).put(payload).flip().asReadOnlyBuffer();
        return ChunkFrame.ofDirect(bodySize, -1, 1, direct, fingerprint, true);
    }

    private static ChunkFrame airTemplateFrame() {
        ByteBuf raw = Unpooled.wrappedBuffer(new byte[32]);
        PatchableTemplate tpl = PatchableTemplate.raw(raw, 1);
        return ChunkFrame.ofTemplate(null, tpl, -1, ChunkFrame.AIR, true);
    }

    @Test
    void flushConsolidationSynchronousWritabilityReentrancyDoesNotCorruptDrainQueue() {
        HorizonStreamer streamer = newTestStreamer();
        int count = 16;
        for (int i = 0; i < count; i++) {
            long pos = ChunkKeys.pack(i, 0);
            streamer.view.queue.put(pos, CompletableFuture.completedFuture(directChunkFrame(300, 1000L + i)));
        }

        AtomicBoolean inOuterDrain = new AtomicBoolean();
        AtomicInteger writableCallbacks = new AtomicInteger();
        AtomicInteger reentrantAttempts = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast("flush", new FlushConsolidationHandler(256, true));
            channel.pipeline().addLast("target", new ChannelDuplexHandler());
            channel.pipeline().addLast("session", new ChannelDuplexHandler() {
                @Override
                public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
                    if (inOuterDrain.get() && ctx.channel().isWritable()) {
                        writableCallbacks.incrementAndGet();
                        if (!streamer.draining) {
                            reentrantAttempts.incrementAndGet();
                            streamer.drainReal(ctx, ctx.pipeline().context("target"),
                                HorizonStreamer.MODE_ZERO_COPY_PREFRAMED, false, true, null,
                                32, System.nanoTime(), System.nanoTime() + HorizonStreamer.MAX_TICK_NANOS);
                        }
                    }
                    super.channelWritabilityChanged(ctx);
                }
            });

            // Small watermarks guarantee target.write() crosses high watermark -> FlushConsolidationHandler
            // calls flushNow() synchronously -> EmbeddedChannel.doWrite drains below low watermark ->
            // channelWritabilityChanged(writable=true) fires synchronously mid-fastIterator!
            channel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(128, 256));
            ChannelHandlerContext sessionCtx = channel.pipeline().context("session");
            ChannelHandlerContext targetCtx = channel.pipeline().context("target");
            // Use sessionCtx.flush() (not channel.flush(), which runs EmbeddedChannel.runPendingTasks())
            // to match PlayerSessionHandler.nettyTick()'s deferred flush (flushPendingCount = 1).
            sessionCtx.flush();

            long now = System.nanoTime();
            int sent;
            inOuterDrain.set(true);
            streamer.draining = true;
            try {
                sent = streamer.drainReal(sessionCtx, targetCtx,
                    HorizonStreamer.MODE_ZERO_COPY_PREFRAMED, false, true, null,
                    count, now, now + HorizonStreamer.MAX_TICK_NANOS);
            } finally {
                streamer.draining = false;
                inOuterDrain.set(false);
            }

            assertTrue(writableCallbacks.get() > 0, "FlushConsolidationHandler must synchronously fire channelWritabilityChanged(writable=true) mid-drain");
            assertEquals(0, reentrantAttempts.get(), "draining guard must block synchronous re-entry");
            assertEquals(2, sent, "chunk 1 triggers synchronous FlushConsolidationHandler flush+writable callback; chunk 2 hits high watermark with flushPendingCount=0 and yields");
            assertEquals(count - sent, streamer.view.queue.size());
            assertEquals(sent, streamer.view.sent.size());

            // Drain remaining queued chunks across subsequent flushes — queue must stay completely intact.
            int totalSent = sent;
            while (!streamer.view.queue.isEmpty()) {
                sessionCtx.flush();
                channel.runPendingTasks();
                assertTrue(channel.isWritable());
                streamer.draining = true;
                try {
                    int batch = streamer.drainReal(sessionCtx, targetCtx,
                        HorizonStreamer.MODE_ZERO_COPY_PREFRAMED, false, true, null,
                        count, now, now + HorizonStreamer.MAX_TICK_NANOS);
                    assertTrue(batch > 0);
                    totalSent += batch;
                } finally {
                    streamer.draining = false;
                }
            }
            assertEquals(count, totalSent);
            assertTrue(streamer.view.queue.isEmpty());
            assertEquals(0, streamer.view.queue.size());
            assertEquals(count, streamer.view.sent.size());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void drainRealHandlesSynchronousResetWithoutNpeOrNegativeQueueSize() {
        for (int mode : new int[]{ HorizonStreamer.MODE_ZERO_COPY_PREFRAMED, HorizonStreamer.MODE_COALESCED_PREFRAMED }) {
            HorizonStreamer streamer = newTestStreamer();
            int frameBytes = mode == HorizonStreamer.MODE_COALESCED_PREFRAMED ? 16 * 1024 : 256;
            for (int i = 0; i < 12; i++) {
                long pos = ChunkKeys.pack(i, 0);
                streamer.view.queue.put(pos, CompletableFuture.completedFuture(directChunkFrame(frameBytes, 2000L + i)));
            }

            AtomicInteger writes = new AtomicInteger();
            EmbeddedChannel channel = new EmbeddedChannel();
            try {
                channel.pipeline().addLast("sink", new ChannelDuplexHandler() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        if (writes.incrementAndGet() == 1) {
                            // Simulate synchronous channel close -> handlerRemoved -> streamer.reset(ctx, true)
                            streamer.reset(channel.pipeline().context("session"), true);
                        }
                        super.write(ctx, msg, promise);
                    }
                });
                channel.pipeline().addLast("target", new ChannelDuplexHandler());
                channel.pipeline().addLast("session", new ChannelDuplexHandler());

                ChannelHandlerContext sessionCtx = channel.pipeline().context("session");
                ChannelHandlerContext targetCtx = channel.pipeline().context("target");
                long now = System.nanoTime();
                assertDoesNotThrow(() -> streamer.drainReal(
                    sessionCtx, targetCtx, mode, mode == HorizonStreamer.MODE_COALESCED_PREFRAMED,
                    true, null, 12, now, now + HorizonStreamer.MAX_TICK_NANOS
                ));

                assertTrue(writes.get() >= 1);
                assertEquals(0, streamer.view.queue.size(), "queue.size() must stay 0 (never -1) after mid-drain reset");
                assertTrue(streamer.view.queue.isEmpty());
                assertTrue(streamer.view.sent.isEmpty());
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void drainRealAbortsCleanlyOnMidWriteNativeChunkQueueMutation() {
        HorizonStreamer streamer = newTestStreamer();
        int total = 12;
        for (int i = 0; i < total; i++) {
            // Explicitly includes chunk (0, 0) whose packed key is 0L.
            long pos = ChunkKeys.pack(i, 0);
            streamer.view.queue.put(pos, CompletableFuture.completedFuture(directChunkFrame(128, 3000L + i)));
        }

        long nativePos = ChunkKeys.pack(5, 0);
        AtomicInteger writes = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast("sink", new ChannelDuplexHandler() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    if (writes.incrementAndGet() == 3) {
                        streamer.view.onNativeChunk(nativePos);
                    }
                    super.write(ctx, msg, promise);
                }
            });
            channel.pipeline().addLast("target", new ChannelDuplexHandler());
            channel.pipeline().addLast("session", new ChannelDuplexHandler());

            ChannelHandlerContext sessionCtx = channel.pipeline().context("session");
            ChannelHandlerContext targetCtx = channel.pipeline().context("target");
            long now = System.nanoTime();

            int firstPass = streamer.drainReal(sessionCtx, targetCtx,
                HorizonStreamer.MODE_ZERO_COPY_PREFRAMED, false, true, null,
                total, now, now + HorizonStreamer.MAX_TICK_NANOS);
            assertEquals(3, firstPass, "drainReal must abort cleanly after view.queueEpoch changes");
            assertEquals(total - 3 - 1, streamer.view.queue.size());

            // Second pass cleanly drains every remaining queued chunk with zero NPE or duplicates.
            int secondPass = streamer.drainReal(sessionCtx, targetCtx,
                HorizonStreamer.MODE_ZERO_COPY_PREFRAMED, false, true, null,
                total, now, now + HorizonStreamer.MAX_TICK_NANOS);
            assertEquals(total - 3 - 1, secondPass);
            assertTrue(streamer.view.queue.isEmpty());
            assertEquals(total - 1, streamer.view.sent.size());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void drainAirHandlesSynchronousResetDuringCoalescedWrite() {
        for (boolean preframed : new boolean[]{ false, true }) {
            HorizonStreamer streamer = newTestStreamer();
            ChunkFrame air = airTemplateFrame();
            for (int i = 0; i < 8; i++) {
                long pos = ChunkKeys.pack(i, 0);
                streamer.view.markSent(pos, 9000L + i, true);
                streamer.view.queue.put(pos, CompletableFuture.completedFuture(air));
            }

            // For preframed=true pass forgetPrefix=null so unloadSingle triggers an immediate write on chunk 1
            // while batchBuf is also exercised across subsequent/coalesced writes.
            byte[] forgetPrefix = preframed ? null : new byte[]{ 9, 0x21 };
            int mode = preframed ? HorizonStreamer.MODE_COALESCED_PREFRAMED : HorizonStreamer.MODE_DIRECT_UNFRAMED;
            AtomicInteger writes = new AtomicInteger();
            EmbeddedChannel channel = new EmbeddedChannel();
            try {
                channel.pipeline().addLast("sink", new ChannelDuplexHandler() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        if (writes.incrementAndGet() == 1) {
                            streamer.reset(channel.pipeline().context("session"), true);
                        }
                        super.write(ctx, msg, promise);
                    }
                });
                channel.pipeline().addLast("target", new ChannelDuplexHandler());
                channel.pipeline().addLast("session", new ChannelDuplexHandler());

                ChannelHandlerContext sessionCtx = channel.pipeline().context("session");
                ChannelHandlerContext targetCtx = channel.pipeline().context("target");
                long now = System.nanoTime();
                assertDoesNotThrow(() -> streamer.drainAir(
                    sessionCtx, targetCtx, mode, preframed,
                    true, null, forgetPrefix, 8, now, now + HorizonStreamer.MAX_TICK_NANOS
                ));

                assertTrue(writes.get() >= 1);
                assertEquals(0, streamer.view.queue.size());
                assertTrue(streamer.view.queue.isEmpty());
                assertTrue(streamer.view.sent.isEmpty());
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void resetWipesStateBeforeUnloadingSoReentrantCallbacksAreSafe() {
        HorizonStreamer streamer = newTestStreamer();
        for (int i = 0; i < 6; i++) {
            long pos = ChunkKeys.pack(i, 0);
            streamer.view.markSent(pos, 5000L + i, true);
            streamer.view.queue.put(pos, CompletableFuture.completedFuture(directChunkFrame(64, 5000L + i)));
        }

        AtomicInteger unloadWrites = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            channel.pipeline().addLast("sink", new ChannelDuplexHandler() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    if (unloadWrites.incrementAndGet() == 1) {
                        // State must already be cleared before any unload packet is written.
                        assertTrue(streamer.view.sent.isEmpty());
                        assertTrue(streamer.view.queue.isEmpty());
                        streamer.fastDrain(channel.pipeline().context("session"));
                        streamer.reset(channel.pipeline().context("session"), true);
                    }
                    super.write(ctx, msg, promise);
                }
            });
            channel.pipeline().addLast("session", new ChannelDuplexHandler());

            streamer.reset(channel.pipeline().context("session"), false);
            assertEquals(6, unloadWrites.get());
            assertTrue(streamer.view.sent.isEmpty());
            assertTrue(streamer.view.queue.isEmpty());
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
