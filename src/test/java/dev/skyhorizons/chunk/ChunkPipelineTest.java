package dev.skyhorizons.chunk;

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
import static dev.skyhorizons.chunk.RegionPresenceIndex.State.*;

class ChunkPipelineTest {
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
            assertNotEquals(ChunkFrame.SYNTHETIC, hash);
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
        for (String id : List.of("hopper", "calibrated_sculk_sensor", "daylight_detector",
                "creaking_heart", "structure_block", "test_block", "test_instance_block")) {
            assertTrue(SkyChunkEncoder.strip(id, true, false), id);
            assertFalse(SkyChunkEncoder.strip(id, false, true), id);
        }
        for (String id : List.of("sign", "mob_spawner", "trial_spawner", "vault", "shelf", "campfire")) {
            assertTrue(SkyChunkEncoder.strip(id, false, true), id);
            assertFalse(SkyChunkEncoder.strip(id, true, false), id);
        }
        for (String id : List.of("skull", "banner", "chest", "ender_chest", "shulker_box", "beacon", "decorated_pot"))
            assertFalse(SkyChunkEncoder.strip(id, true, true), id);
        assertTrue(Settings.Strip.DEFAULT_NO_TAG.contains("ender_chest"));

        var custom = new Settings.Strip(true, true, Set.of("beacon"), Set.of("skull"), Set.of("chest"));
        assertTrue(SkyChunkEncoder.strip("beacon", custom));
        assertTrue(SkyChunkEncoder.strip("skull", custom));
        assertFalse(SkyChunkEncoder.strip("hopper", custom));
        assertFalse(SkyChunkEncoder.strip("sign", custom));
    }

    @Test void compressedTemplateRoundTripsCoordinatesAndAllLightBytes() throws IOException {
        for (int length : new int[] {110, 53500, 90000}) {
            byte[] raw = new byte[length];
            new Random(length).nextBytes(raw);
            raw[0] = (byte) 0x99;
            raw[1] = 1;
            var data = Unpooled.wrappedBuffer(raw);
            var template = new ChunkFrame.EmptyTemplate(data, 2);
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
            var pBuf = Unpooled.wrappedBuffer(passthrough);
            int pLen = net.minecraft.network.VarInt.read(pBuf);
            assertEquals(raw.length, pLen);
            assertArrayEquals(raw, Arrays.copyOfRange(passthrough, pBuf.readerIndex(), passthrough.length));
            assertEquals(0, data.readerIndex());

            var small = ChunkFrame.encodeWire(data, raw.length + 1);
            var sBuf = Unpooled.wrappedBuffer(small);
            int sLen = net.minecraft.network.VarInt.read(sBuf);
            assertEquals(raw.length + 1, sLen);
            assertEquals(0, sBuf.readByte());
            assertArrayEquals(raw, Arrays.copyOfRange(small, sBuf.readerIndex(), small.length));

            var compressed = ChunkFrame.encodeWire(data, raw.length);
            assertEquals(0, data.readerIndex());
            var cBuf = Unpooled.wrappedBuffer(compressed);
            int cBodyLen = net.minecraft.network.VarInt.read(cBuf);
            assertEquals(compressed.length - cBuf.readerIndex(), cBodyLen);
            int cUncompLen = net.minecraft.network.VarInt.read(cBuf);
            assertEquals(raw.length, cUncompLen);
            try (var in = new InflaterInputStream(new ByteArrayInputStream(compressed, cBuf.readerIndex(), cBuf.readableBytes()))) {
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
            var template = ChunkFrame.EmptyTemplate.raw(data, 1);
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
    void volatileNbtNormalizationStripsSpawnerDelay() {
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.putShort("Delay", (short) 42);
        tag.putString("id", "minecraft:mob_spawner");
        var normalized = SkyChunkEncoder.normalizeVolatileNbt(tag);
        assertFalse(normalized.contains("Delay"));
        assertEquals("minecraft:mob_spawner", normalized.getStringOr("id", ""));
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
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        var dirt = net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState();
        var buf = new BlockDeltaBuffer(4, 2);
        long pos = HorizonPacer.key(5, 6);

        // Deduplicates repeated edits to same (sectionY, localPos) and preserves latest BlockState
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 1, stone));
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 1, dirt));
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 2, stone));
        List<Long> tripped = new ArrayList<>();
        var b1 = buf.drain(tripped);
        assertTrue(tripped.isEmpty());
        assertEquals(1, b1.size());
        assertEquals(2, b1.getFirst().totalBlocks());
        assertSame(dirt, b1.getFirst().sections().get(4).get((short) 1));
        assertSame(stone, b1.getFirst().sections().get(4).get((short) 2));

        // Second consecutive active window still allowed (streak=2 <= max=2)
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 3, stone));
        assertEquals(1, buf.drain(tripped).size());
        assertTrue(tripped.isEmpty());

        // Third consecutive active window trips circuit breaker (streak=3 > max=2)
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 4, stone));
        assertTrue(buf.drain(tripped).isEmpty());
        assertEquals(List.of(pos), tripped);
        tripped.clear();

        // Empty window breaks the streak -> next window starts fresh at streak=1
        assertTrue(buf.drain(tripped).isEmpty());
        assertEquals(BlockDeltaBuffer.Result.QUEUED, buf.record(pos, 4, (short) 5, stone));
        assertEquals(1, buf.drain(tripped).size());
        assertTrue(tripped.isEmpty());

        // Block-count burst (> maxBlocksPerChunk=4) trips immediately
        long burstPos = HorizonPacer.key(9, 9);
        assertEquals(BlockDeltaBuffer.Result.TRIPPED,
            buf.recordSection(burstPos, 4, new short[]{1, 2, 3, 4, 5},
                new net.minecraft.world.level.block.state.BlockState[]{stone, stone, stone, stone, stone}));
        assertEquals(0, buf.pendingChunks());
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

    @Test void decodeWirePayloadHandlesRawUncompressedAndCompressedModes() {
        byte[] packetId = {0x27};
        byte[] body = new byte[512];
        for (int i = 0; i < body.length; i++) body[i] = (byte) ((i >>> 3) & 7);
        ByteBuf full = Unpooled.buffer(packetId.length + body.length);
        try {
            full.writeBytes(packetId).writeBytes(body);

            // 1. Raw mode (threshold < 0)
            byte[] rawWire = ChunkFrame.encodeWire(full, -1, 4);
            var rawFrame = new ChunkFrame(null, full.readableBytes(), -1, packetId.length, rawWire, 11L, true);
            assertEquals(full.readableBytes(), rawFrame.wireBodyLength());
            assertArrayEquals(body, ChunkFrame.decodeWirePayload(rawWire, rawFrame.wireOffset(), -1, packetId.length));

            // 2. Compression enabled, below threshold (VarInt(bodyLen) + VarInt(0) uncompressed frame)
            byte[] belowWire = ChunkFrame.encodeWire(full, 1024, 4);
            var belowFrame = new ChunkFrame(null, full.readableBytes(), 1024, packetId.length, belowWire, 22L, true);
            assertEquals(0, belowWire[belowFrame.wireOffset()]);
            assertArrayEquals(body, ChunkFrame.decodeWirePayload(belowWire, belowFrame.wireOffset(), 1024, packetId.length));

            // 3. Compression enabled, above threshold (VarInt(bodyLen) + VarInt(uncompLen) + zlib stream)
            byte[] compWire = ChunkFrame.encodeWire(full, 256, 4);
            var lazyFrame = new ChunkFrame(null, full.readableBytes(), 256, packetId.length, compWire, 99L, true);
            assertTrue(compWire.length < full.readableBytes(), "Expected zlib compression to shrink payload");
            assertArrayEquals(body, ChunkFrame.decodeWirePayload(compWire, lazyFrame.wireOffset(), 256, packetId.length));

            // 4. Lazy frame weight counts only wire + overhead when packet == null
            assertEquals(compWire.length + 256, lazyFrame.weight());

            // 5. EmptyTemplate.writeFramed prepends exact VarInt(bodyBytes) matching write()
            var tmpl = new ChunkFrame.EmptyTemplate(full, packetId.length, 6);
            ByteBuf framed = tmpl.writeFramed(Unpooled.buffer(tmpl.framedBytes()), 42, -99);
            ByteBuf bodyOnly = tmpl.write(Unpooled.buffer(tmpl.bytes()), 42, -99);
            try {
                assertEquals(tmpl.framedBytes(), framed.readableBytes());
                int framedLen = net.minecraft.network.VarInt.read(framed);
                assertEquals(bodyOnly.readableBytes(), framedLen);
                assertEquals(bodyOnly, framed.slice());
            } finally {
                framed.release();
                bodyOnly.release();
            }
        } finally {
            full.release();
        }
    }

    @Test void emptyTemplateMaterializeFramedPreservesZlibAndCoordinates() {
        var buf = Unpooled.buffer(1024);
        try {
            buf.writeByte(0x27); // 1-byte packet id
            buf.writeInt(0).writeInt(0);
            for (int i = 0; i < 512; i++) buf.writeByte((i * 31) & 0xFF);
            var compressed = new ChunkFrame.EmptyTemplate(buf, 1, java.util.zip.Deflater.BEST_COMPRESSION);
            var uncompressed = ChunkFrame.EmptyTemplate.uncompressed(buf, 1);
            var raw = ChunkFrame.EmptyTemplate.raw(buf, 1);

            for (int[] coord : new int[][]{{0, 0}, {12, -34}, {-999, 12345}}) {
                int cx = coord[0], cz = coord[1];
                for (var mode : new Object[][]{{compressed, 256}, {uncompressed, 256}, {raw, -1}}) {
                    var tpl = (ChunkFrame.EmptyTemplate) mode[0];
                    int thresh = (Integer) mode[1];
                    byte[] framed = tpl.materializeFramed(cx, cz);
                    var frame = new ChunkFrame(null, tpl.uncompressedBytes(), thresh, tpl.idLength(), framed, ChunkFrame.SYNTHETIC, false);
                    byte[] payload = ChunkFrame.decodeWirePayload(frame.wire(), frame.wireOffset(), thresh, frame.idLength());
                    var decoded = Unpooled.wrappedBuffer(payload);
                    try {
                        assertEquals(cx, decoded.readInt());
                        assertEquals(cz, decoded.readInt());
                        assertEquals(512, decoded.readableBytes());
                        for (int i = 0; i < 512; i++) {
                            assertEquals((byte) ((i * 31) & 0xFF), decoded.readByte());
                        }
                    } finally {
                        decoded.release();
                    }
                }
            }
        } finally {
            buf.release();
        }
    }

    @Test void undergroundHintIndexMergesRangesAndExpiresByTtl() {
        var idx = new UndergroundHintIndex();
        assertTrue(idx.isEmpty());
        long t0 = 1_000_000_000L;
        assertNull(idx.get(10, -20, t0));

        // First registration triggers cache upgrade
        assertTrue(idx.register(10, -20, -48, -16, List.of(), t0));
        assertFalse(idx.isEmpty());
        var h1 = idx.get(10, -20, t0 + 1_000L);
        assertNotNull(h1);
        assertEquals(-48, h1.minY());
        assertEquals(-16, h1.maxY());

        // Sub-range already covered refreshes TTL without redundant upgrade
        assertFalse(idx.register(10, -20, -40, -20, List.of(), t0 + 5_000_000_000L));

        // Expanded Y range triggers upgrade and merges min/max
        assertTrue(idx.register(10, -20, -64, 0, List.of(), t0 + 10_000_000_000L));
        var h2 = idx.get(10, -20, t0 + 10_000_000_000L);
        assertNotNull(h2);
        assertEquals(-64, h2.minY());
        assertEquals(0, h2.maxY());

        // After TTL expiry, hint is pruned and index returns to empty fast-exit state
        assertNull(idx.get(10, -20, t0 + 10_000_000_000L + UndergroundHintIndex.HINT_TTL_NS + 1L));
        assertTrue(idx.isEmpty());
    }

    @Test void chunkBorderIndexSpilloverAndCoherentFastPaths() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var border = new ChunkBorderIndex();

        // 1. Spillover record & consume (air ignored, non-air preserved, consumed once)
        var leaves = net.minecraft.world.level.block.Blocks.OAK_LEAVES.defaultBlockState();
        var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        border.recordSpillover(5, 6, 1, 80, 2, air);
        border.recordSpillover(5, 6, 1, 80, 2, leaves);
        var taken = border.takeSpillover(5, 6);
        assertNotNull(taken);
        assertEquals(1, taken.size());
        assertEquals(1, taken.getFirst().x());
        assertEquals(80, taken.getFirst().y());
        assertEquals(2, taken.getFirst().z());
        assertSame(leaves, taken.getFirst().state());
        assertNull(border.takeSpillover(5, 6));

        // 2. Coherent void neighbor detection (>= 2 cardinal neighbors)
        assertFalse(border.hasCoherentVoidNeighbors(10, 10));
        border.publishSynthetic(10, 9, null, 24, ChunkBorderIndex.TAG_VOID, null);
        assertFalse(border.hasCoherentVoidNeighbors(10, 10));
        border.publishSynthetic(11, 10, null, 24, ChunkBorderIndex.TAG_VOID, null);
        assertTrue(border.hasCoherentVoidNeighbors(10, 10));

        // 3. Coherent deep-ocean neighbor biome prediction (>= 2 matching cardinal neighbors)
        var snap = new SkyChunkEncoder.Snapshot(24);
        var layer = new DataLayer();
        layer.set(0, 5, 7, 14);   // West face (x=0)
        layer.set(15, 5, 7, 12);  // East face (x=15)
        layer.set(3, 5, 0, 1);    // Level 1 does not propagate across border -> excluded
        snap.block[3] = layer;    // section index 2
        border.publishSynthetic(20, 20, snap, 24, ChunkBorderIndex.TAG_NORMAL, null);
        var sum = border.get(20, 20);
        assertNotNull(sum);
        assertNull(sum.lightOnFace(ChunkBorderIndex.DIR_N));
        assertNotNull(sum.lightOnFace(ChunkBorderIndex.DIR_W));
        assertEquals(1, sum.lightOnFace(ChunkBorderIndex.DIR_W).length);
        assertNotNull(sum.lightOnFace(ChunkBorderIndex.DIR_E));
        assertEquals(1, sum.lightOnFace(ChunkBorderIndex.DIR_E).length);
    }

    @Test void undergroundHintIndexWavefrontHopPreservesMinHopAndDirection() {
        var idx = new UndergroundHintIndex();
        long t0 = 5_000_000_000L;
        assertTrue(idx.register(3, 4, -48, -16, List.of(), 2, 1, 0, t0));
        var h1 = idx.get(3, 4, t0 + 10);
        assertNotNull(h1);
        assertEquals(2, h1.hop());
        assertEquals(1, h1.dirX());
        assertEquals(0, h1.dirZ());

        // Merging a closer hop (hop=1) updates min hop while keeping direction
        assertTrue(idx.register(3, 4, -64, -16, List.of(), 1, 0, -1, t0 + 20));
        var h2 = idx.get(3, 4, t0 + 30);
        assertNotNull(h2);
        assertEquals(1, h2.hop());
        assertEquals(-64, h2.minY());
    }

    @Test void snapshotResetAndSyntheticLightSkipZeroCheckWork() {
        var snap = new SkyChunkEncoder.Snapshot(4);
        snap.synthetic = true;
        snap.stripped = true;
        snap.sky[1] = new DataLayer(new byte[2048]);
        snap.heights.put(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, new long[37]);

        // skipZeroCheck=true avoids 2048-byte zero scan for synthetic layers
        var mask = new BitSet();
        var dark = new BitSet();
        var out = new ArrayList<byte[]>();
        SkyChunkEncoder.lights(snap.sky, mask, dark, out, true);
        assertTrue(mask.get(1));
        assertFalse(dark.get(1));
        assertEquals(1, out.size());

        // reset() clears all reusable fields cleanly
        snap.reset();
        assertFalse(snap.synthetic);
        assertFalse(snap.stripped);
        assertNull(snap.sky[1]);
        assertTrue(snap.heights.isEmpty());
        assertFalse(SyntheticStructureCache.needsBeardifier(List.of()));
    }
}
