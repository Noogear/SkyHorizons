package dev.skyhorizons.stream;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.DirtyThrottle;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.core.TokenBucket;
import org.junit.jupiter.api.Test;

import java.util.Set;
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
}
