package dev.skyhorizons;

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
import static dev.skyhorizons.RegionPresenceIndex.State.*;

class HorizonsTest {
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

    @Test void masksAreIndependentAtSignAndWordBoundaries() {
        var mask = new RegionPresenceIndex.Mask();
        for (int i = 0; i < 1024; i++) mask.set((i & 31) - 32, (i >> 5) - 32, i % 3 == 1);
        for (int i = 0; i < 1024; i++) assertEquals(i % 3 == 1 ? PRESENT : EMPTY, mask.get(i, i >> 5));
        mask.set(-1, -1, true);
        assertEquals(PRESENT, mask.get(31, 31));
        mask.set(-1, -1, false);
        assertEquals(EMPTY, mask.get(31, 31));
    }

    @Test void anvilRejectsBrokenAndMixedFiles(@TempDir Path dir) throws IOException {
        assertNull(RegionPresenceIndex.read(dir, 0, 0));
        Path file = dir.resolve("r.-1.0.mca");
        Files.write(file, new byte[10]);
        assertNull(RegionPresenceIndex.read(dir, -1, 0));
        var bytes = ByteBuffer.allocate(8200);
        bytes.putInt(31 * 4, (2 << 8) + 1);
        Files.write(file, bytes.array());
        var mask = RegionPresenceIndex.read(dir, -1, 0);
        assertEquals(PRESENT, mask.get(-1, 0));
        assertEquals(EMPTY, mask.get(-2, 0));
        assertEquals(EMPTY, RegionPresenceIndex.read(dir, 1, 0).get(33, 0));
        Files.createFile(dir.resolve("r.1.0.linear"));
        assertNull(RegionPresenceIndex.read(dir, 1, 0));
        bytes.putInt(0, 500 << 8 | 1);
        Files.write(file, bytes.array());
        assertNull(RegionPresenceIndex.read(dir, -1, 0));
    }

    @Test void oldHeaderCannotUndoConstruction(@TempDir Path dir) throws IOException {
        Files.write(dir.resolve("r.0.0.mca"), new byte[8192]);
        List<Runnable> tasks = new ArrayList<>();
        var index = new RegionPresenceIndex(dir, tasks::add);
        long now = System.nanoTime();
        assertEquals(UNKNOWN, index.get(1, 2, now));
        assertEquals(UNKNOWN, index.get(2, 2, now));
        assertEquals(1, tasks.size());
        index.observe(1, 2, true, now);
        tasks.getFirst().run();
        assertEquals(PRESENT, index.get(1, 2, now));
        assertEquals(EMPTY, index.get(2, 2, now));
    }

    @Test void observationNearExpirySurvivesRotation() {
        var index = new RegionPresenceIndex(null, Runnable::run);
        index.observe(0, 0, false, 0);
        index.observe(1, 1, true, 29_999_999_999L);
        index.observe(2, 2, false, 30_000_000_001L);
        assertEquals(PRESENT, index.get(1, 1, 30_000_000_002L));
        assertEquals(UNKNOWN, index.get(0, 0, 30_000_000_002L));
        index.observe(1, 1, false, 30_000_000_003L);
        assertEquals(EMPTY, index.get(1, 1, 30_000_000_004L));
        assertEquals(UNKNOWN, index.get(1, 1, 62_000_000_000L));
    }

    @Test void repeatedEditsDoNotReprobeEachTick(@TempDir Path dir) throws IOException {
        Files.write(dir.resolve("r.0.0.mca"), new byte[8192]);
        List<Runnable> tasks = new ArrayList<>();
        var index = new RegionPresenceIndex(dir, tasks::add);
        assertEquals(UNKNOWN, index.get(0, 0, -10L));
        tasks.removeFirst().run();
        long now = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            index.observe(0, 0, true, now + i);
            assertEquals(PRESENT, index.get(0, 0, now + i));
        }
        assertTrue(tasks.isEmpty());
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

    @Test void permissionLookupOnlyRecognizesConfiguredRange() {
        for (int i = 2; i <= 96; i++) assertEquals(i, Settings.distanceFor("skyhorizons.distance." + i));
        for (String suffix : List.of("", "*", "-3", "97", "32.foo", "1", "9999999999999"))
            assertEquals(0, Settings.distanceFor("skyhorizons.distance." + suffix));
        assertEquals(0, Settings.distanceFor("other.distance.32"));
    }

    @Test void weightedEvictionAndAuthoritativeExpiry() {
        var a = new FrameCache.Key(null, 1);
        var b = new FrameCache.Key(null, 2);
        var c = new FrameCache.Key(null, 3);
        var frame = new ChunkFrame(null, 30, 0, new byte[20], 42, true);
        var cache = new FrameCache(2L * frame.weight(), 60);
        cache.put(a, frame, 0);
        cache.put(b, frame, 0);
        cache.expireAt(a, 20);
        // Trailing-edge debounce can push deadline forward, but never past original TTL (60)
        cache.expireAt(a, 32);
        cache.put(c, frame, 3);
        assertNull(cache.get(b, 12));
        var hit = cache.get(a, 30);
        assertSame(frame, hit.getNow(null));
        assertSame(hit, cache.get(a, 31));
        assertNull(cache.get(a, 32));
        cache.expireAt(c, 200); // clamped to c's ttlExpires (63)
        assertNotNull(cache.get(c, 62));
        assertNull(cache.get(c, 63));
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

    @Test void deadlinesSurviveNanoTimeWrap() {
        long start = Long.MAX_VALUE - 5;
        var index = new RegionPresenceIndex(null, Runnable::run);
        index.observe(1, -2, true, start);
        assertEquals(PRESENT, index.get(1, -2, start + 10));
        assertEquals(UNKNOWN, index.get(1, -2, start + 30_000_000_000L));
        var cache = new FrameCache(4096, 100);
        var key = new FrameCache.Key(null, 1);
        cache.put(key, new ChunkFrame(null, 4, -1, null, 42, true), start);
        assertNotNull(cache.get(key, start));
        cache.expireAt(key, start + 11);
        assertNotNull(cache.get(key, start + 10));
        assertNull(cache.get(key, start + 11));
    }

    @Test void frameIdentityDependsOnReadableContentOnly() {
        var data = Unpooled.wrappedBuffer(new byte[]{5, 10, 20, 30}).readerIndex(1);
        var copy = data.copy();
        try {
            long hash = ChunkFrame.fingerprint(data);
            assertEquals(hash, ChunkFrame.fingerprint(copy));
            assertNotEquals(ChunkFrame.AIR, hash);
            assertNotEquals(ChunkFrame.NATIVE, hash);
            assertEquals(1, data.readerIndex());
            copy.setByte(1, 21);
            assertNotEquals(hash, ChunkFrame.fingerprint(copy));
        } finally {
            data.release();
            copy.release();
        }
    }

    @Test void realLightDistinguishesMissingDarkAndPopulatedSections() {
        var mask = new BitSet();
        var dark = new BitSet();
        var bytes = new byte[2048];
        bytes[45] = 37;
        var layers = new DataLayer[]{null, new DataLayer(), new DataLayer(bytes), null, new DataLayer(new byte[2048])};
        var data = SkyChunkEncoder.lights(layers, mask, dark);
        assertEquals(BitSet.valueOf(new long[]{4}), mask);
        assertEquals(BitSet.valueOf(new long[]{18}), dark);
        assertEquals(1, data.size());
        assertArrayEquals(bytes, data.getFirst());
    }

    @Test void starlightStatesUseTheRuntimeConversion() {
        var bytes = new byte[2048];
        bytes[0] = 42;
        var light = new SWMRNibbleArray(bytes);
        var saved = light.getSaveState();
        assertArrayEquals(bytes, SkyChunkEncoder.layer(new DataLayer(saved.data), saved.state).getData());
        assertNull(SkyChunkEncoder.layer(null, saved.state));
        light.setHidden();
        light.updateVisible();
        assertNull(SkyChunkEncoder.layer(new DataLayer(bytes), light.getSaveState().state));
        assertNull(SkyChunkEncoder.layer(null, -1));
        assertNull(SkyChunkEncoder.layer(null, Integer.MAX_VALUE));
    }

    public record TestLight(byte[] getBacking) {}
    public record TestSection(TestLight getSkyLight, TestLight getBlockLight) {
        public Object getBlockStatesTag() { return null; }
        public Object getBiomeTag() { return null; }
    }
    public record TestSlime(TestSection[] getSections) {
        public TestSlime getChunk(int x, int z) { return this; }
        public Iterable<?> getTileEntities() { return null; }
        public Object getHeightMaps() { return null; }
    }

    @Test void slimeAcceptsSparseSectionsAndMissingOptionalTags() throws ReflectiveOperationException {
        var part = new TestSection(new TestLight(null), new TestLight(new byte[2048]));
        var shortColumn = new TestSlime(new TestSection[]{null, part});
        var longColumn = new TestSlime(new TestSection[]{null, part, part, part});
        for (var source : List.of(shortColumn, longColumn)) {
            var storage = new SlimeStorage(source, TestSlime.class, null, 1);
            var tag = storage.read(1, 2, -4, 2 + (source == shortColumn ? 1 : 0));
            assertFalse(tag.contains("Heightmaps"));
            var sections = tag.getListOrEmpty("sections");
            assertEquals(1, sections.size());
            var section = sections.getCompoundOrEmpty(0);
            assertEquals(-3, section.getIntOr("Y", 0));
            assertFalse(section.contains("block_states"));
            assertFalse(section.contains("biomes"));
            assertFalse(section.contains("SkyLight"));
            assertTrue(section.contains("BlockLight"));
        }
    }

    @Test void strippingPreservesDecorations() {
        assertTrue(SkyChunkEncoder.strip("hopper", true, false));
        assertFalse(SkyChunkEncoder.strip("hopper", false, true));
        assertTrue(SkyChunkEncoder.strip("mob_spawner", false, true));
        assertFalse(SkyChunkEncoder.strip("sign", true, false));
        for (String id : List.of("skull", "banner", "chest", "shulker_box"))
            assertFalse(SkyChunkEncoder.strip(id, true, true));
    }

    @Test void compressedTemplateRoundTripsCoordinatesAndAllLightBytes() throws IOException {
        for (int length : new int[] {110, 53500, 90000}) {
            byte[] raw = new byte[length];
            new Random(length).nextBytes(raw);
            raw[0] = (byte) 0x99;
            raw[1] = 1;
            var data = Unpooled.wrappedBuffer(raw);
            var template = new EmptyTemplate(data, 2);
            for (int x : new int[] {0, 42, -1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                var buf = template.write(Unpooled.buffer(template.bytes()), x, ~x);
                data.setInt(2, x).setInt(6, ~x);
                assertEquals(length, varInt(buf));
                byte[] wire = new byte[buf.readableBytes()];
                buf.readBytes(wire);
                try (var in = new InflaterInputStream(new ByteArrayInputStream(wire))) {
                    assertArrayEquals(raw, in.readAllBytes());
                }
                buf.release();
            }
            data.release();
        }
    }

    @Test void compressionRespectsThresholdAndPreservesSource() throws IOException {
        byte[] raw = new byte[4096];
        new Random(73).nextBytes(raw);
        var data = Unpooled.wrappedBuffer(raw);
        try {
            var passthrough = ChunkFrame.encodeWire(data, -1);
            assertArrayEquals(raw, passthrough);
            assertEquals(0, data.readerIndex());
            var small = ChunkFrame.encodeWire(data, raw.length + 1);
            assertEquals(0, small[0]);
            assertArrayEquals(raw, Arrays.copyOfRange(small, 1, small.length));
            var compressed = ChunkFrame.encodeWire(data, raw.length);
            assertEquals(0, data.readerIndex());
            try (var in = new InflaterInputStream(new ByteArrayInputStream(compressed, 2, compressed.length - 2))) {
                assertArrayEquals(raw, in.readAllBytes());
            }
        } finally {
            data.release();
        }
    }

    @Test void rawEmptyTemplatePatchesCoordinatesWithoutCompression() {
        byte[] raw = new byte[128];
        new Random(99).nextBytes(raw);
        raw[0] = 0x27;
        var data = Unpooled.wrappedBuffer(raw);
        try {
            var template = EmptyTemplate.raw(data, 1);
            assertTrue(template.isRaw());
            assertEquals(raw.length, template.bytes());
            var out = template.write(Unpooled.buffer(template.bytes()), 123, -456);
            try {
                byte[] expected = raw.clone();
                Unpooled.wrappedBuffer(expected).setInt(1, 123).setInt(5, -456);
                byte[] actual = new byte[out.readableBytes()];
                out.readBytes(actual);
                assertArrayEquals(expected, actual);
            } finally {
                out.release();
            }
        } finally {
            data.release();
        }
    }

    private int varInt(ByteBuf buf) {
        int n = 0, shift = 0, b;
        do {
            b = buf.readUnsignedByte();
            n |= (b & 127) << shift;
            shift += 7;
        } while (b >= 128);
        return n;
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

    @Test void frameCacheTracksHitsMissesAndSize() {
        var cache = new FrameCache(4096, 100);
        var key = new FrameCache.Key(null, 99);
        assertNull(cache.get(key, 0));
        assertEquals(0, cache.hits());
        assertEquals(1, cache.misses());
        var frame = new ChunkFrame(null, 30, 0, new byte[20], 77, true);
        cache.put(key, frame, 0);
        assertEquals(1, cache.size());
        assertEquals(frame.weight(), cache.usedBytes());
        assertNotNull(cache.get(key, 10));
        assertEquals(1, cache.hits());
        assertEquals(1, cache.misses());
    }

    @Test void permissionTrackerFallsBackGracefullyWithoutLuckPerms() {
        var tracker = new PermissionTracker(null, id -> {}, () -> {});
        tracker.refreshProvider(true);
        assertFalse(tracker.eventDriven());
        tracker.close();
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

    @Test void regionPresenceHeaderDiffReportsOfflineDeletionsAndCreations(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("r.0.0.mca");
        var bytes = ByteBuffer.allocate(8200);
        bytes.putInt((2 * 32 + 1) * 4, (2 << 8) + 1); // chunk (1, 2) present
        Files.write(file, bytes.array());
        List<Runnable> tasks = new ArrayList<>();
        Set<Long> changed = new HashSet<>();
        var index = new RegionPresenceIndex(dir, tasks::add, changed::add);
        long t0 = 100L;
        assertEquals(UNKNOWN, index.get(1, 2, t0));
        tasks.removeFirst().run();
        assertTrue(changed.isEmpty());
        assertEquals(PRESENT, index.get(1, 2, t0));
        // Offline delete (1, 2) and create (5, 3)
        bytes.putInt((2 * 32 + 1) * 4, 0);
        bytes.putInt((3 * 32 + 5) * 4, (2 << 8) + 1);
        Files.write(file, bytes.array());
        long t1 = System.nanoTime() + 40_000_000_000L;
        index.get(1, 2, t1);
        tasks.removeFirst().run();
        assertEquals(Set.of(HorizonPacer.key(1, 2), HorizonPacer.key(5, 3)), changed);
        assertEquals(EMPTY, index.get(1, 2, t1));
        assertEquals(PRESENT, index.get(5, 3, t1));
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

    @Test
    void volatileNbtNormalizationStripsSpawnerDelay() {
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.putShort("Delay", (short) 42);
        tag.putString("id", "minecraft:mob_spawner");
        var normalized = SkyChunkEncoder.normalizeVolatileNbt(tag);
        assertFalse(normalized.contains("Delay"));
        assertEquals("minecraft:mob_spawner", normalized.getStringOr("id", ""));
    }

    @Test
    void compressionSettingsReusePaperDefaultAndAllowOverrides() {
        var cfg = new org.bukkit.configuration.file.YamlConfiguration();
        cfg.set("horizon-distance", 32);
        cfg.set("workers", 2);
        cfg.set("strip.non-rendered-containers", true);
        cfg.set("strip.far-be-nbt", true);
        cfg.set("cache.max-mib", 128);
        cfg.set("cache.ttl-seconds", 1200);
        cfg.set("refresh.delta-interval-ticks", 15);
        cfg.set("refresh.delta-max-blocks", 64);
        cfg.set("refresh.hot-refresh-seconds", 15);
        cfg.set("refresh.quiet-reset-seconds", 90);
        cfg.set("pacing.real-chunks-per-tick", 6);
        cfg.set("pacing.empty-chunks-per-tick", 32);
        cfg.set("pacing.player-mib-per-second", 4);
        cfg.set("pacing.global-mib-per-second", 128);
        cfg.set("bedrock-skip", true);

        // Omitted compression section (with Bukkit defaults attached) defaults to paper + air-level 9
        var embedded = new org.bukkit.configuration.file.YamlConfiguration();
        embedded.set("compression.chunk-level", "default");
        embedded.set("compression.air-level", 9);
        cfg.setDefaults(embedded);
        var defaults = Settings.read(cfg);
        assertEquals(Settings.PAPER_COMPRESSION, defaults.chunkCompressionLevel());
        assertEquals(java.util.zip.Deflater.DEFAULT_COMPRESSION, defaults.resolveChunkCompressionLevel());
        assertEquals(java.util.zip.Deflater.BEST_COMPRESSION, defaults.airCompressionLevel());

        // Explicit overrides work cleanly
        cfg.set("compression.chunk-level", 4);
        cfg.set("compression.air-level", "default");
        var custom = Settings.read(cfg);
        assertEquals(4, custom.resolveChunkCompressionLevel());
        assertEquals(java.util.zip.Deflater.DEFAULT_COMPRESSION, custom.airCompressionLevel());

        // Raw pacing defaults to auto: max(player*8, 32 MiB/s) and max(global*2, 256 MiB/s)
        assertEquals(32L << 20, custom.effectivePlayerRate(true));
        assertEquals(256L << 20, custom.effectiveGlobalRate(true));
        assertEquals(4L << 20, custom.effectivePlayerRate(false));
        assertEquals(128L << 20, custom.effectiveGlobalRate(false));

        cfg.set("pacing.raw-player-mib-per-second", 64);
        cfg.set("pacing.raw-global-mib-per-second", 512);
        var rawCustom = Settings.read(cfg);
        assertEquals(64L << 20, rawCustom.effectivePlayerRate(true));
        assertEquals(512L << 20, rawCustom.effectiveGlobalRate(true));

        // Raw deferred ChunkFrame avoids double-counting packet + wire bytes
        var rawFrame = new ChunkFrame(null, 40000, -1, 1, new byte[40000], 12345L, true);
        assertEquals(40000 + 256, rawFrame.weight());

        // Out-of-range rejected
        cfg.set("compression.chunk-level", 12);
        assertThrows(IllegalArgumentException.class, () -> Settings.read(cfg));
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

    @Test void statsFormatterRendersOverviewAndCapsPlayerList() {
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        var snap = new StatsFormatter.GlobalSnapshot(
            754, "raw/velocity", 32, 32L << 20, 256L << 20, true,
            new StatsFormatter.WorldSummary(List.of("world (anti-xray)", "skyblock"), List.of("resource_world")),
            19_293_798L, 128L << 20, 420, 942, 58, 4, 256,
            1520, 8430, 9950, 0, 67_318_579L, 312, 89, 12, 18, 1, true, 12, 24);
        var lines = StatsFormatter.formatOverview(snap);
        assertEquals(6, lines.size());
        assertTrue(plain.serialize(lines.get(0)).contains("12m 34s"));
        assertTrue(plain.serialize(lines.get(1)).contains("raw/velocity"));
        assertTrue(plain.serialize(lines.get(2)).contains("world (anti-xray)"));
        assertTrue(plain.serialize(lines.get(2)).contains("resource_world"));
        assertTrue(plain.serialize(lines.get(3)).contains("94.2% hit"));
        assertTrue(plain.serialize(lines.get(4)).contains("100.0% direct"));
        assertTrue(plain.serialize(lines.get(5)).contains("congested(fallback)=1"));

        // Empty players list
        assertEquals(1, StatsFormatter.formatPlayers(List.of()).size());

        // 15 players -> capped to 10 + header + overflow hint; congested player sorted first
        List<StatsFormatter.PlayerSnapshot> players = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            players.add(new StatsFormatter.PlayerSnapshot(
                "Player" + i, "skyblock", 32, 8, 32, 100 + i, i, 0, 2,
                "direct(raw)", 131072, 16384, 24, i == 7, true));
        }
        var pLines = StatsFormatter.formatPlayers(players);
        assertEquals(12, pLines.size()); // header + 10 players + "... and 5 more"
        assertTrue(plain.serialize(pLines.get(1)).startsWith("Player7"));
        assertTrue(plain.serialize(pLines.get(1)).contains("[FALLBACK]"));
        assertTrue(plain.serialize(pLines.get(11)).contains("and 5 more"));

        assertEquals("0s", StatsFormatter.formatUptime(0));
        assertEquals("1h 1m 1s", StatsFormatter.formatUptime(3661));
        assertEquals("512 B", StatsFormatter.formatBytes(512));
        assertEquals("2.0 KiB", StatsFormatter.formatBytes(2048));
    }

    @Test void dirtyPolicyTwoStateColdHotAndQuietReset() {
        long s = 1_000_000_000L;
        var policy = new DirtyPolicy(new DirtyPolicy.Config(8 * s, 15 * s, 90 * s));
        long pos = HorizonPacer.key(3, -5);

        // Cold state: fixed 8s interval, never pushes an existing deadline forward
        assertEquals(8 * s, policy.onDirty(pos, 0));
        assertEquals(8 * s, policy.onDirty(pos, 3 * s));
        assertFalse(policy.isHot(pos, 3 * s));

        // Rebuild in cold state keeps it cold
        policy.onRebuildStart(pos, 8 * s);
        assertFalse(policy.isHot(pos, 9 * s));
        assertEquals(17 * s, policy.onDirty(pos, 9 * s));

        // Trip switches immediately to hot; subsequent cycles use fixed 15s
        assertEquals(17 * s, policy.trip(pos, 10 * s));
        assertTrue(policy.isHot(pos, 10 * s));
        policy.onRebuildStart(pos, 17 * s);
        assertEquals(33 * s, policy.onDirty(pos, 18 * s));

        // Quiet for 90s resets back to cold (8s)
        policy.onRebuildStart(pos, 33 * s);
        assertFalse(policy.isHot(pos, 123 * s));
        assertEquals(131 * s, policy.onDirty(pos, 123 * s));

        // Clear drops hot state
        policy.trip(pos, 124 * s);
        assertTrue(policy.isHot(pos, 124 * s));
        policy.clear(pos);
        assertFalse(policy.isHot(pos, 124 * s));

        // Invalid ordering rejected
        assertThrows(IllegalArgumentException.class, () -> new DirtyPolicy.Config(10, 5, 60));
    }

    @Test void blockDeltaBufferDeduplicatesAndTripsByCountAndStreak() {
        var buf = new BlockDeltaBuffer(4, 2);
        long pos = HorizonPacer.key(5, 6);

        // Deduplicates repeated edits to same (sectionY, localPos)
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 1));
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 1));
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 2));
        List<Long> tripped = new ArrayList<>();
        var b1 = buf.drain(tripped);
        assertTrue(tripped.isEmpty());
        assertEquals(1, b1.size());
        assertEquals(2, b1.getFirst().totalBlocks());

        // Second consecutive active window still allowed (streak=2 <= max=2)
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 3));
        assertEquals(1, buf.drain(tripped).size());
        assertTrue(tripped.isEmpty());

        // Third consecutive active window trips circuit breaker (streak=3 > max=2)
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 4));
        assertTrue(buf.drain(tripped).isEmpty());
        assertEquals(List.of(pos), tripped);
        tripped.clear();

        // Empty window breaks the streak -> next window starts fresh at streak=1
        assertTrue(buf.drain(tripped).isEmpty());
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 5));
        assertEquals(1, buf.drain(tripped).size());
        assertTrue(tripped.isEmpty());

        // Block-count burst (> maxBlocksPerChunk=4) trips immediately
        long burstPos = HorizonPacer.key(9, 9);
        assertEquals(BlockDeltaBuffer.Result.TRIPPED,
            buf.recordSection(burstPos, 4, new short[]{1, 2, 3, 4, 5}));
        assertEquals(0, buf.pendingChunks());
    }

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

    @Test void starlightDiskLightAcceptsLeafV11PaperV10AndRequiresByteTag() {
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.putInt(ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil.STARLIGHT_VERSION_TAG, 10);
        assertFalse(SkyChunkEncoder.hasValidDiskLight(tag, 11, true)); // missing isLightOn ByteTag

        tag.putString("isLightOn", "true");
        assertFalse(SkyChunkEncoder.hasValidDiskLight(tag, 11, true)); // wrong tag type

        tag.putBoolean("isLightOn", false);
        assertTrue(SkyChunkEncoder.hasValidDiskLight(tag, 11, true));   // Paper v10 full chunk on Leaf v11
        assertFalse(SkyChunkEncoder.hasValidDiskLight(tag, 11, false)); // non-full chunk rejected
        assertFalse(SkyChunkEncoder.hasValidDiskLight(tag, 12, true));  // mismatched version rejected

        tag.putInt(ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil.STARLIGHT_VERSION_TAG, 11);
        assertTrue(SkyChunkEncoder.hasValidDiskLight(tag, 11, false));  // matching version accepted
        assertFalse(SkyChunkEncoder.hasValidDiskLight(tag, 10, true));  // newer v11 rejected on v10

        tag.remove(ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil.STARLIGHT_VERSION_TAG);
        assertFalse(SkyChunkEncoder.hasValidDiskLight(tag, 11, true));  // vanilla isLightOn=false rejected
        tag.putBoolean("isLightOn", true);
        assertTrue(SkyChunkEncoder.hasValidDiskLight(tag, 11, false));  // vanilla isLightOn=true accepted
    }

    @Test void biomeOnlyRetrogenDetectionMatchesMc264Format() {
        var tag = new net.minecraft.nbt.CompoundTag();
        var retrogen = new net.minecraft.nbt.CompoundTag();
        var statuses = new net.minecraft.nbt.ListTag();
        statuses.add(net.minecraft.nbt.StringTag.valueOf("minecraft:biomes"));
        retrogen.put("statuses_to_rerun", statuses);
        retrogen.putString("target_status", "minecraft:full");
        tag.put("retrogen", retrogen);
        tag.putString("status", "minecraft:noise_biomes");

        assertTrue(SkyChunkEncoder.isBiomeOnlyRetrogen(tag));
        retrogen.putBoolean("has_below_zero_retrogen", true);
        assertFalse(SkyChunkEncoder.isBiomeOnlyRetrogen(tag));
        retrogen.putBoolean("has_below_zero_retrogen", false);
        retrogen.putString("target_status", "minecraft:light");
        assertFalse(SkyChunkEncoder.isBiomeOnlyRetrogen(tag));
        retrogen.putString("target_status", "minecraft:full");
        statuses.add(net.minecraft.nbt.StringTag.valueOf("minecraft:light"));
        assertFalse(SkyChunkEncoder.isBiomeOnlyRetrogen(tag));
    }
}
