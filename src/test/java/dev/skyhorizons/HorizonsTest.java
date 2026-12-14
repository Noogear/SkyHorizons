package dev.skyhorizons;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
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

    @Test void weightedEvictionAndFirstDirtyTime() {
        var a = new FrameCache.Key(null, 1);
        var b = new FrameCache.Key(null, 2);
        var c = new FrameCache.Key(null, 3);
        var frame = new ChunkFrame(null, 30, 0, new byte[20]);
        var cache = new FrameCache(2L * frame.weight(), 60, 30);
        cache.put(a, frame, 0);
        cache.put(b, frame, 0);
        cache.dirty(a, 2);
        cache.dirty(a, 10);
        cache.put(c, frame, 3);
        assertNull(cache.get(b, 12));
        assertSame(frame, cache.get(a, 31));
        assertNull(cache.get(a, 32));
        assertNull(cache.get(c, 63));
    }

    @Test void bandwidthRefillsWithoutMultiplyingPerTick() {
        var budget = new HorizonPacer.Budget(1000);
        assertTrue(budget.spend(50, 1));
        assertFalse(budget.spend(1, 1));
        assertTrue(budget.spend(100, 100_000_001));
        assertFalse(budget.spend(1, 100_000_001));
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
