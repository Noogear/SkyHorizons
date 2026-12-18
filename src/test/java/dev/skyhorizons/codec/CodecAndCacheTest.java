package dev.skyhorizons.codec;

import dev.skyhorizons.chunk.FrameCache;
import dev.skyhorizons.chunk.WatcherRegistry;
import dev.skyhorizons.core.ChunkKeys;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.network.protocol.Packet;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.*;

final class CodecAndCacheTest {

    @Test
    void wireCompressorRawAndCompressedRoundTrip() {
        byte[] payload = "SkyHorizons v2 zero-copy pre-serialized chunk frame payload!".repeat(20)
            .getBytes(StandardCharsets.UTF_8);
        ByteBuf buf = Unpooled.wrappedBuffer(payload);
        try {
            byte[] raw = WireCompressor.encodeWire(buf, -1, Deflater.DEFAULT_COMPRESSION);
            int prefixLen = WireCompressor.varIntPrefixLength(raw);
            assertEquals(payload.length, raw.length - prefixLen, "Raw mode preserves payload length after VarInt frame prefix");

            buf.readerIndex(0);
            byte[] compressed = WireCompressor.encodeWire(buf, 64, Deflater.DEFAULT_COMPRESSION);
            assertTrue(compressed.length < payload.length, "Repetitive payload should compress smaller than raw");

            byte[] framed = WireCompressor.prependLength(compressed, compressed.length);
            assertTrue(framed.length > compressed.length);
        } finally {
            buf.release();
        }
    }

    @Test
    void patchableTemplateRawPatchesCoordsInPlace() {
        ByteBuf data = Unpooled.buffer(10);
        try {
            data.writeByte(0x10);
            data.writeInt(0);
            data.writeInt(0);
            data.writeByte(0x7F);
            var tpl = PatchableTemplate.raw(data, 1);
            byte[] framed = tpl.materializeFramed(42, -17);
            int prefixLen = WireCompressor.varIntPrefixLength(framed);
            assertEquals(0x10, framed[prefixLen]);
            int x = ((framed[prefixLen + 1] & 0xFF) << 24) | ((framed[prefixLen + 2] & 0xFF) << 16)
                | ((framed[prefixLen + 3] & 0xFF) << 8) | (framed[prefixLen + 4] & 0xFF);
            int z = ((framed[prefixLen + 5] & 0xFF) << 24) | ((framed[prefixLen + 6] & 0xFF) << 16)
                | ((framed[prefixLen + 7] & 0xFF) << 8) | (framed[prefixLen + 8] & 0xFF);
            assertEquals(42, x);
            assertEquals(-17, z);
        } finally {
            data.release();
        }
    }

    @Test
    void frameCacheS3FifoEvictionAndExpiration() {
        var cache = new FrameCache(2048, 5_000L);
        Object worldKey = new Object();
        var table = cache.register(worldKey);

        ChunkFrame f1 = new ChunkFrame(null, -1, 1, 300, new byte[300], 111L, false);
        ChunkFrame f2 = new ChunkFrame(null, -1, 1, 300, new byte[300], 222L, false);
        ChunkFrame f3 = new ChunkFrame(null, -1, 1, 1400, new byte[1400], 333L, false);

        cache.putDirect(table, ChunkKeys.pack(1, 1), f1, 1_000L);
        cache.putDirect(table, ChunkKeys.pack(2, 2), f2, 1_000L);
        assertNotNull(cache.getDirect(table, ChunkKeys.pack(1, 1), 1_500L));
        assertEquals(1, cache.hits());

        cache.putDirect(table, ChunkKeys.pack(3, 3), f3, 1_500L);
        assertTrue(cache.usedBytes() <= 2048, "Cache must stay within byte budget after eviction");

        assertNull(cache.getDirect(table, ChunkKeys.pack(3, 3), 10_000L));
        assertTrue(cache.misses() >= 1);

        cache.unregister(worldKey);
        assertEquals(0, cache.size());
    }

    @Test
    void watcherRegistryNotifiesAndRemovesCleanly() {
        var registry = new WatcherRegistry();
        AtomicInteger scheduled = new AtomicInteger();
        WatcherRegistry.Watcher w = new WatcherRegistry.Watcher() {
            @Override public void schedule(long pos, long deadline) { scheduled.incrementAndGet(); }
            @Override public void sendDeltas(long pos, List<Packet<?>> packets) {}
            @Override public void calibrate(long pos, boolean present) {}
            @Override public boolean watchesHorizon(long pos) { return true; }
            @Override public boolean hasDeliveredRealHorizon(long pos) { return true; }
        };
        registry.add(w);
        registry.scheduleAll(ChunkKeys.pack(0, 0), 100L);
        assertEquals(1, scheduled.get());
        registry.remove(w);
        registry.scheduleAll(ChunkKeys.pack(0, 0), 200L);
        assertEquals(1, scheduled.get());
    }
}
