package dev.skyhorizons.stream;

import dev.skyhorizons.core.ChunkKeys;
import org.junit.jupiter.api.Test;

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
}
