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

    @Test void weightedEvictionAndFirstDirtyTime() {
        var a = new FrameCache.Key(null, 1);
        var b = new FrameCache.Key(null, 2);
        var c = new FrameCache.Key(null, 3);
        var frame = new ChunkFrame(null, 30, 0, new byte[20], 42);
        var cache = new FrameCache(2L * frame.weight(), 60, 30);
        cache.put(a, frame, 0);
        cache.put(b, frame, 0);
        cache.dirty(a, 2);
        cache.dirty(a, 10);
        cache.put(c, frame, 3);
        assertNull(cache.get(b, 12));
        var hit = cache.get(a, 30);
        assertSame(frame, hit.getNow(null));
        assertSame(hit, cache.get(a, 31));
        assertNull(cache.get(a, 32));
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
        var cache = new FrameCache(4096, 100, 10);
        var key = new FrameCache.Key(null, 1);
        cache.put(key, new ChunkFrame(null, 4, -1, null, 42), start);
        assertNotNull(cache.get(key, start));
        cache.dirty(key, start + 1);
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
            assertNull(ChunkFrame.compress(data, -1));
            var small = ChunkFrame.compress(data, raw.length + 1);
            assertEquals(0, small[0]);
            assertArrayEquals(raw, Arrays.copyOfRange(small, 1, small.length));
            var compressed = ChunkFrame.compress(data, raw.length);
            assertEquals(0, data.readerIndex());
            try (var in = new InflaterInputStream(new ByteArrayInputStream(compressed, 2, compressed.length - 2))) {
                assertArrayEquals(raw, in.readAllBytes());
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
}
