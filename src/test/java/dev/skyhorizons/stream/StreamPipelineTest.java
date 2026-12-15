package dev.skyhorizons.stream;

import dev.skyhorizons.*;

import dev.skyhorizons.chunk.*;
import dev.skyhorizons.stream.*;
import dev.skyhorizons.farplayer.*;
import dev.skyhorizons.nms.*;
import dev.skyhorizons.integration.*;
import dev.skyhorizons.command.*;
import dev.skyhorizons.listener.*;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import net.minecraft.world.level.chunk.DataLayer;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.zip.InflaterInputStream;

import static org.junit.jupiter.api.Assertions.*;

class StreamPipelineTest {
    @Test void everyRingExactlyOnceIncludingNegativeCoordinates() {
        Set<Long> seen = new HashSet<>();
        for (int r = 0; r <= 96; r++) {
            int end = (2 * r + 1) * (2 * r + 1);
            while (seen.size() < end) {
                long pos = HorizonPacer.spiral(-45, 22, seen.size());
                assertTrue(seen.add(pos));
                assertEquals(r, Math.max(Math.abs((int) pos + 45), Math.abs((int) (pos >> 32) - 22)));
            }
        }
    }

    @Test void cachedPipelineRejectsInsertionAndReplacement() {
        var channel = new EmbeddedChannel();
        try {
            var pipeline = channel.pipeline();
            pipeline.addLast("compress", new ChannelOutboundHandlerAdapter());
            pipeline.addLast("encoder", new ChannelOutboundHandlerAdapter());
            pipeline.addLast("bridge", new ChannelOutboundHandlerAdapter());
            var chain = new ChannelHandlerContext[]{pipeline.context("compress"), pipeline.context("encoder"),
                pipeline.context("bridge")};
            assertTrue(DirectPath.intact(chain));
            pipeline.addBefore("encoder", "translator", new ChannelOutboundHandlerAdapter());
            assertFalse(DirectPath.intact(chain));
            pipeline.remove("translator");
            assertTrue(DirectPath.intact(chain));
            pipeline.replace("compress", "compress", new ChannelOutboundHandlerAdapter());
            assertFalse(DirectPath.intact(chain));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test void bandwidthHandlesNegativeZeroAndWrappedClock() {
        for (long start : new long[]{-200_000_000L, 0, Long.MAX_VALUE - 1}) {
            var budget = new HorizonPacer.Budget(1000);
            assertTrue(budget.spend(50, start));
            assertFalse(budget.spend(1, start));
            assertFalse(budget.spend(1, start - 1));
            assertTrue(budget.spend(100, start + 100_000_000L));
            assertFalse(budget.spend(1, start + 100_000_000L));
        }
    }

    @Test void bandwidthRefillsWithoutMultiplyingPerTick() {
        var budget = new HorizonPacer.Budget(1000);
        assertTrue(budget.spend(50, 1));
        assertFalse(budget.spend(1, 1));
        assertTrue(budget.spend(100, 100_000_001));
        assertFalse(budget.spend(1, 100_000_001));
    }

    @Test void nativeHandoffSurvivesMovementAndCalibrationUntilEdited() {
        var view = new ChunkView();
        long pos = HorizonPacer.key(0, 0);
        view.move(0, 0, 32, 3);
        assertFalse(view.forget(pos));
        assertTrue(view.missing(pos));
        view.nativeChunk(pos);
        view.schedule(pos, 0);
        assertTrue(view.forget(pos));
        assertTrue(view.forget(pos));
        view.move(6, 0, 32, 3);
        view.calibrate(pos, true);
        view.collect(6_000_000_000L);
        assertTrue(view.refresh.isEmpty());
        assertFalse(view.missing(pos));
        assertTrue(view.delivered(pos, ChunkFrame.NATIVE));
        view.schedule(pos, 7_000_000_000L);
        view.schedule(pos, 8_000_000_000L);
        view.collect(6_999_999_999L);
        assertTrue(view.refresh.isEmpty());
        view.collect(7_000_000_000L);
        assertTrue(view.refresh.contains(pos));
        view.nativeChunk(pos);
        assertTrue(view.refresh.isEmpty());
        view.move(40, 0, 32, 3);
        assertFalse(view.forget(pos));
    }

    @Test void calibrationRetriesOnlyChangedAirAndDropsStaleQueuedFrames() {
        var view = new ChunkView();
        view.move(0, 0, 32, 3);
        assertFalse(view.delivered(5, ChunkFrame.AIR));
        view.sent.put(5, ChunkFrame.AIR);
        view.sent.put(6, 42);
        view.queue.put(7, new java.util.concurrent.CompletableFuture<>());
        view.queue.put(8, new java.util.concurrent.CompletableFuture<>());
        view.move(1, 0, 32, 3);
        view.calibrate(5, false);
        view.calibrate(6, true);
        view.calibrate(7, true);
        view.collect(0);
        assertEquals(Set.of(7L), view.refresh);
        assertEquals(Set.of(8L), view.queue.keySet());
        view.calibrate(5, true);
        view.calibrate(6, false);
        view.collect(1);
        assertEquals(Set.of(5L, 6L, 7L), view.refresh);
        view.reset(true);
        assertTrue(view.refresh.isEmpty());
        assertTrue(view.queue.isEmpty());
        assertTrue(view.missing(5));
    }

    @Test void delayedRefreshRespectsViewChangesAndClockWrap() {
        var view = new ChunkView();
        view.move(0, 0, 32, 3);
        view.schedule(10, Long.MAX_VALUE);
        view.schedule(11, Long.MIN_VALUE);
        view.schedule(80, Long.MIN_VALUE);
        view.collect(Long.MAX_VALUE);
        assertEquals(Set.of(10L), view.refresh);
        view.collect(Long.MIN_VALUE);
        assertEquals(Set.of(10L, 11L), view.refresh);
        view.schedule(12, Long.MIN_VALUE + 5);
        view.move(80, 0, 32, 3);
        view.collect(Long.MIN_VALUE + 6);
        assertTrue(view.refresh.isEmpty());
    }

    @Test void chunkOrderCoversCylindricalRingsWithForwardBiasAndExactCursor() {
        int expected = 0;
        for (int z = -8; z <= 8; z++)
            for (int x = -8; x <= 8; x++)
                if (ChunkOrder.within(x, z, 8)) expected++;
        assertTrue(expected < 17 * 17); // Cylindrical cuts ~21.5% corner chunks

        for (int dir = 0; dir <= 8; dir++) {
            long[] offsets = ChunkOrder.offsets(8, dir);
            assertEquals(expected, offsets.length);
            Set<Long> seen = new HashSet<>();
            int prevRing = 0;
            for (long packed : offsets) {
                assertTrue(seen.add(packed));
                int ox = (int) packed, oz = (int) (packed >> 32);
                assertTrue(ChunkOrder.within(ox, oz, 8));
                int ring = ChunkOrder.circleRing(ox, oz);
                assertTrue(ring >= prevRing);
                prevRing = ring;
            }
            int cursor = ChunkOrder.startCursor(offsets, 3);
            for (int i = 0; i < offsets.length; i++) {
                int ox = (int) offsets[i], oz = (int) (offsets[i] >> 32);
                assertEquals(i < cursor, ChunkOrder.within(ox, oz, 3));
            }
        }
        // Moving +X (direction 1) should prioritize (+8, 0) ahead of (-8, 0) in ring 8.
        int east = ChunkOrder.direction(1.0, 0.0);
        assertEquals(1, east);
        long[] eastOrder = ChunkOrder.offsets(8, east);
        int posEast = -1, posWest = -1;
        for (int i = 0; i < eastOrder.length; i++) {
            int ox = (int) eastOrder[i], oz = (int) (eastOrder[i] >> 32);
            if (ox == 8 && oz == 0) posEast = i;
            if (ox == -8 && oz == 0) posWest = i;
        }
        assertTrue(posEast >= 0 && posWest > posEast);
        assertEquals(0, ChunkOrder.direction(0.0, 0.0));
    }

    @Test void nativeChunkReturnsTrueOnlyOnResend() {
        var view = new ChunkView();
        long pos = HorizonPacer.key(3, -4);
        assertFalse(view.nativeChunk(pos));
        assertTrue(view.nativeChunk(pos));
        view.move(0, 0, 32, 3);
        assertTrue(view.forget(pos));
        assertFalse(view.nativeChunk(pos));
    }

    @Test
    void linkPacerGrowsAndBacksOffOnCongestion() {
        var pacer = new LinkPacer();
        long t = 1_000_000_000L;
        assertTrue(pacer.allows(t));
        int initial = pacer.window();
        pacer.sent(initial, t);
        assertTrue(pacer.shouldProbe(t));
        int id = pacer.startProbe(t);
        // Fast pong (5ms RTT, 0 queue delay) -> window grows
        assertTrue(pacer.acknowledge(id, t + 5_000_000L));
        int grown = pacer.window();
        assertTrue(grown > initial);
        assertEquals(0, pacer.outstanding());

        // Congested pong (+80ms queue delay > 60ms threshold) -> window backs off to 2/3
        t += 200_000_000L;
        pacer.sent(grown, t);
        int id2 = pacer.startProbe(t);
        assertTrue(pacer.acknowledge(id2, t + 85_000_000L));
        assertTrue(pacer.window() < grown);
        assertFalse(pacer.acknowledge(id2, t + 90_000_000L));

        // Probe timeout -> enters fallback mode and recovers on next valid pong
        t += 200_000_000L;
        pacer.sent(1024, t);
        int id3 = pacer.startProbe(t);
        pacer.tick(t + 2_100_000_000L);
        assertTrue(pacer.inFallback());
        assertEquals(LinkPacer.MIN_WINDOW, pacer.window());
    }

    @Test
    void chunkViewSuppressesExactPromotionAndPreservesAcrossCalibrate() {
        var view = new ChunkView();
        view.move(0, 0, 32, 8);
        long pos = HorizonPacer.key(10, 0);

        // Exact air chunk sent in horizon -> calibrate(false) must NOT clear exactSent -> entering native suppresses resend
        view.markSent(pos, ChunkFrame.AIR, true);
        view.calibrate(pos, false);
        assertEquals(ChunkView.NATIVE_SUPPRESSED, view.onNativeChunk(pos));
        // Second native packet for the same chunk is a real resend -> NATIVE_REPLACED
        assertEquals(ChunkView.NATIVE_REPLACED, view.onNativeChunk(pos));

        // Stripped chunk (exact=false) -> entering native must forward full native packet
        long pos2 = HorizonPacer.key(11, 0);
        view.markSent(pos2, 0x12345L, false);
        assertEquals(ChunkView.NATIVE_FORWARD, view.onNativeChunk(pos2));

        // Exact chunk edited while in horizon (schedule called) -> must forward full native packet
        long pos3 = HorizonPacer.key(12, 0);
        view.markSent(pos3, 0x54321L, true);
        view.schedule(pos3, System.nanoTime() + 1_000_000L);
        assertEquals(ChunkView.NATIVE_FORWARD, view.onNativeChunk(pos3));
    }

    @Test void nativeBridgeDistinguishesSameVsCrossDimensionRespawn() {
        var overworld = net.minecraft.resources.ResourceKey.create(
            net.minecraft.core.registries.Registries.DIMENSION,
            net.minecraft.resources.Identifier.withDefaultNamespace("overworld"));
        var nether = net.minecraft.resources.ResourceKey.create(
            net.minecraft.core.registries.Registries.DIMENSION,
            net.minecraft.resources.Identifier.withDefaultNamespace("the_nether"));
        assertTrue(NativeBridge.isDimensionChange(null, overworld));
        assertFalse(NativeBridge.isDimensionChange(overworld, overworld));
        assertTrue(NativeBridge.isDimensionChange(overworld, nether));
    }

    @Test void fakeChannelDetectionRejectsEmbeddedAndSpoofedChannels() {
        assertTrue(SkyHorizons.isFakeChannel(null));
        var embedded = new EmbeddedChannel();
        try {
            assertTrue(SkyHorizons.isFakeChannel(embedded));
        } finally {
            embedded.finishAndReleaseAll();
        }
        var fake = new FakeChannel();
        try {
            assertTrue(SkyHorizons.isFakeChannel(fake));
        } finally {
            fake.finishAndReleaseAll();
        }
    }

    private static final class FakeChannel extends EmbeddedChannel {}

    @Test void chunkViewDeliveredHorizonAndImmediateZeroPolicy() {
        var immediate = new DirtyPolicy(new DirtyPolicy.Config(0, 0, 0));
        long pos = HorizonPacer.key(0, 0);
        long t = Long.MAX_VALUE - 5;
        assertEquals(t, immediate.onDirty(pos, t));
        immediate.onRebuildStart(pos, t);
        assertEquals(t + 10, immediate.trip(pos, t + 10));

        var view = new ChunkView();
        view.move(0, 0, 32, 3);
        long far = HorizonPacer.key(12, 0);
        assertFalse(view.hasDeliveredHorizon(far));
        view.markSent(far, 12345L, true);
        assertTrue(view.hasDeliveredHorizon(far));
        view.markSent(far, ChunkFrame.NATIVE, true);
        assertFalse(view.hasDeliveredHorizon(far));
        view.markSent(far, ChunkFrame.AIR, true);
        assertTrue(view.hasDeliveredHorizon(far));
        view.nativeChunk(far);
        assertFalse(view.hasDeliveredHorizon(far));
    }

    @Test void nativeRangeMatchesPaperWantChunkSentAndEliminatesLoginDuplicates() {
        for (int r = 2; r <= 16; r++) {
            int bound = r + 3;
            for (int dx = -bound; dx <= bound; dx++) {
                for (int dz = -bound; dz <= bound; dz++) {
                    boolean paperWantSent = Math.abs(dx) <= r + 1 && Math.abs(dz) <= r + 1
                        && net.minecraft.server.level.ChunkTrackingView.isWithinDistance(0, 0, r, dx, dz, true);
                    assertEquals(paperWantSent, ChunkOrder.inNativeRange(dx, dz, r),
                        "Mismatch at r=" + r + " dx=" + dx + " dz=" + dz);
                }
            }
        }

        // Simulate login before Paper delivers any native chunks (horizon=20, native=10, exact=false e.g. Anti-Xray).
        int horizon = 20, nativeRadius = 10;
        var view = new ChunkView();
        view.move(0, 0, horizon, nativeRadius);
        long[] offsets = ChunkOrder.offsets(horizon, 0);
        int cursor = ChunkOrder.startCursor(offsets, nativeRadius);
        var horizonSent = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (int i = cursor; i < offsets.length; i++) {
            long pos = offsets[i];
            if (!view.inInner(pos) && view.missing(pos)) {
                horizonSent.add(pos);
                view.markSent(pos, 999L, false);
            }
        }
        assertTrue(horizonSent.size() > 0);

        // Paper now delivers every chunk inside wantChunkSent(10): ZERO overlap / duplicate packets allowed.
        int duplicates = 0;
        for (int dx = -nativeRadius - 2; dx <= nativeRadius + 2; dx++) {
            for (int dz = -nativeRadius - 2; dz <= nativeRadius + 2; dz++) {
                if (!ChunkOrder.inNativeRange(dx, dz, nativeRadius)) continue;
                long pos = HorizonPacer.key(dx, dz);
                if (horizonSent.contains(pos)) duplicates++;
                int status = view.onNativeChunk(pos);
                assertEquals(ChunkView.NATIVE_FORWARD, status, "Unexpected native status at " + dx + "," + dz);
            }
        }
        assertEquals(0, duplicates, "Horizon must never pre-send any chunk inside Paper wantChunkSent");

        // Verify movement cancels any queued chunk that enters the native outer edge (dx=11, dz=0 for r=10).
        long edgePos = HorizonPacer.key(12, 0);
        view.queue.put(edgePos, new java.util.concurrent.CompletableFuture<>());
        view.move(1, 0, horizon, nativeRadius); // edgePos is now at dx=11, inside wantChunkSent(10)
        assertFalse(view.queue.containsKey(edgePos));
    }

    @Test void crescentEnterExitAndNativeExitTablesMatchExactSetDifference() {
        int[] radii = {8, 16, 32};
        for (int r : radii) {
            int retain = r + ChunkOrder.UNLOAD_MARGIN;
            for (int sx = -1; sx <= 1; sx++) {
                for (int sz = -1; sz <= 1; sz++) {
                    if (sx == 0 && sz == 0) continue;

                    // 1. enterOffsets(r, sx, sz) == C(x1, z1, r) \ C(x0, z0, r)
                    var expectedEnter = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                    for (int ox = -r; ox <= r; ox++) {
                        for (int oz = -r; oz <= r; oz++) {
                            if (ChunkOrder.within(ox, oz, r) && !ChunkOrder.within(ox + sx, oz + sz, r)) {
                                expectedEnter.add(HorizonPacer.key(ox, oz));
                            }
                        }
                    }
                    long[] actualEnter = ChunkOrder.enterOffsets(r, sx, sz);
                    assertEquals(expectedEnter.size(), actualEnter.length, "enter size mismatch r=" + r);
                    int prevDist = -1;
                    for (long off : actualEnter) {
                        assertTrue(expectedEnter.remove(off), "unexpected enter offset");
                        int ox = (int) off, oz = (int) (off >> 32);
                        int d = ox * ox + oz * oz;
                        assertTrue(d >= prevDist, "enterOffsets must be sorted by distSq");
                        prevDist = d;
                    }
                    assertTrue(expectedEnter.isEmpty());

                    // 2. enterOffsets(retain, -sx, -sz) == C(x0, z0, retain) \ C(x1, z1, retain)
                    var expectedExit = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                    for (int ox = -retain; ox <= retain; ox++) {
                        for (int oz = -retain; oz <= retain; oz++) {
                            if (ChunkOrder.within(ox, oz, retain) && !ChunkOrder.within(ox - sx, oz - sz, retain)) {
                                expectedExit.add(HorizonPacer.key(ox, oz));
                            }
                        }
                    }
                    long[] actualExit = ChunkOrder.enterOffsets(retain, -sx, -sz);
                    assertEquals(expectedExit.size(), actualExit.length, "exit size mismatch retain=" + retain);
                    for (long off : actualExit) {
                        assertTrue(expectedExit.remove(off), "unexpected exit offset");
                    }
                    assertTrue(expectedExit.isEmpty());
                }
            }
        }

        // 3. nativeExitOffsets(v, sx, sz) == inNativeRange(0,0,v) \ inNativeRange(sx,sz,v)
        for (int v : new int[]{4, 10}) {
            int limit = v + 1;
            for (int sx = -1; sx <= 1; sx++) {
                for (int sz = -1; sz <= 1; sz++) {
                    if (sx == 0 && sz == 0) continue;
                    var expected = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                    for (int ox = -limit; ox <= limit; ox++) {
                        for (int oz = -limit; oz <= limit; oz++) {
                            if (ChunkOrder.inNativeRange(ox, oz, v) && !ChunkOrder.inNativeRange(ox - sx, oz - sz, v)) {
                                expected.add(HorizonPacer.key(ox, oz));
                            }
                        }
                    }
                    long[] actual = ChunkOrder.nativeExitOffsets(v, sx, sz);
                    assertEquals(expected.size(), actual.length, "nativeExit size mismatch v=" + v);
                    for (long off : actual) {
                        assertTrue(expected.remove(off), "unexpected nativeExit offset");
                    }
                    assertTrue(expected.isEmpty());
                }
            }
        }
    }

    @Test void unloadMarginRetainsBoundaryRingAndAdvertisesPlusOne() {
        assertEquals(10, NativeBridge.advertisedRadius(10, 10));
        assertEquals(10, NativeBridge.advertisedRadius(10, 0));
        assertEquals(20 + ChunkOrder.UNLOAD_MARGIN, NativeBridge.advertisedRadius(10, 20));
        assertEquals(ChunkOrder.MAX_RADIUS + ChunkOrder.UNLOAD_MARGIN,
            NativeBridge.advertisedRadius(10, ChunkOrder.MAX_RADIUS));

        var view = new ChunkView();
        int r = 16;
        view.move(0, 0, r, 6);
        long westEdge = HorizonPacer.key(-r, 0);
        view.markSent(westEdge, 42L, true);
        assertTrue(view.inLoadRadius(westEdge));
        assertTrue(view.inRetainRadius(westEdge));

        // 1-chunk step east: westEdge is at distance r+1 -> outside loadRadius, still inside retainRadius (0 unload!)
        view.move(1, 0, r, 6);
        assertFalse(view.inLoadRadius(westEdge));
        assertTrue(view.inRetainRadius(westEdge));
        assertTrue(view.watchesHorizon(westEdge));

        // Stepping back west: westEdge is back in loadRadius with zero resend needed
        view.move(0, 0, r, 6);
        assertTrue(view.inLoadRadius(westEdge));
        assertTrue(view.hasChunk(westEdge));

        // 2-chunk step east: westEdge is at distance r+2 -> outside retainRadius, eligible for batch unload
        view.move(2, 0, r, 6);
        assertFalse(view.inRetainRadius(westEdge));
        var removed = new it.unimi.dsi.fastutil.longs.LongArrayList();
        removed.add(westEdge);
        view.sent.remove(westEdge);
        view.removeExactSentBatch(removed);
        assertFalse(view.hasChunk(westEdge));
        assertEquals(ChunkView.NATIVE_FORWARD, view.onNativeChunk(westEdge));
    }

}
