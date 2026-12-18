package dev.skyhorizons.chunk;

import dev.skyhorizons.stream.HorizonPacer;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class Round2ExploreBenchmarkTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // Fair apples-to-apples benchmark: both decode from an already-filled 4 KiB ByteBuffer (no extra array copy).
    @Test
    void benchR2_RegionMaskFromHeaderFair() {
        byte[] headerBytes = new byte[4096];
        ByteBuffer hdr = ByteBuffer.wrap(headerBytes);
        Random rng = new Random(77);
        for (int i = 0; i < 1024; i++) {
            int val = rng.nextBoolean() ? (((2 + i) << 8) | 1) : 0;
            hdr.putInt(val);
        }
        long fakeFileSize = 10_000L * 4096L;

        ByteBuffer buf = ByteBuffer.wrap(headerBytes);
        RegionPresenceIndex.Mask ref = decodeOldFair(buf, fakeFileSize);
        buf.clear();
        RegionPresenceIndex.Mask fast = RegionPresenceIndex.Mask.fromHeader(buf, fakeFileSize);
        assertNotNull(ref);
        assertNotNull(fast);
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                assertEquals(ref.get(x, z), fast.get(x, z), "Mismatch at " + x + "," + z);
            }
        }

        int sink = 0;
        for (int i = 0; i < 5000; i++) {
            buf.clear();
            sink += decodeOldFair(buf, fakeFileSize).get(0, 0).ordinal();
            buf.clear();
            sink += RegionPresenceIndex.Mask.fromHeader(buf, fakeFileSize).get(0, 0).ordinal();
        }

        int iters = 40_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            buf.clear();
            sink += decodeOldFair(buf, fakeFileSize).get(1, 1).ordinal();
        }
        long oldNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            buf.clear();
            sink += RegionPresenceIndex.Mask.fromHeader(buf, fakeFileSize).get(1, 1).ordinal();
        }
        long newNs = System.nanoTime() - t1;

        System.out.printf("FAIR R2-1 (RegionMask decode only, 4KiB): old=%.1f ns/hdr, new=%.1f ns/hdr, speedup=%.2fx (sink=%d)%n",
            oldNs / (double) iters, newNs / (double) iters, (double) oldNs / newNs, sink & 1);
    }

    private static RegionPresenceIndex.Mask decodeOldFair(ByteBuffer table, long bytes) {
        var result = new RegionPresenceIndex.Mask();
        for (int i = 0; i < 1024; i++) {
            int value = table.getInt();
            int offset = value >>> 8, length = value & 255;
            if (value != 0 && (offset < 2 || length == 0 || (offset + length - 1) * 4096L >= bytes)) return null;
            result.set(i, i >> 5, value != 0);
        }
        return result;
    }

    // Verifies preframed coalescing vs non-preframed per-packet safety on actual HorizonPacer.unloadBatch.
    @Test
    void verifyAndBenchR2_UnloadBatchCoalescing() {
        byte[] prefix = new byte[]{0x0C, 0x00, 0x1A};
        int count = 200;
        int frameLen = prefix.length + 8;
        LongArrayList positions = new LongArrayList(count);
        for (int i = 0; i < count; i++) positions.add(((long) i << 32) | (i & 0xffffffffL));

        var ch = new EmbeddedChannel(new ChannelOutboundHandlerAdapter());
        var ctx = ch.pipeline().firstContext();
        try {
            // 1. preframed == true: must coalesce into 1 ByteBuf (200 * 11 = 2200 <= 4096) with exact bytes
            HorizonPacer.unloadBatch(ctx, ctx, true, prefix, positions);
            ch.flush();
            assertEquals(1, ch.outboundMessages().size(), "preframed=true must coalesce into 1 ByteBuf");
            ByteBuf out = ch.readOutbound();
            assertEquals(count * frameLen, out.readableBytes());
            for (int i = 0; i < count; i++) {
                for (byte b : prefix) assertEquals(b, out.readByte());
                assertEquals(positions.getLong(i), out.readLong());
            }
            out.release();

            // 2. preframed == false: must emit 1 ByteBuf per chunk so Varint21LengthFieldPrepender frames each packet
            HorizonPacer.unloadBatch(ctx, ctx, false, prefix, positions);
            ch.flush();
            assertEquals(count, ch.outboundMessages().size(), "preframed=false must NOT concatenate packets");
            for (int i = 0; i < count; i++) {
                ByteBuf single = ch.readOutbound();
                assertEquals(frameLen, single.readableBytes());
                single.release();
            }

            // 3. Benchmark actual HorizonPacer.unloadBatch (preframed=false per-packet vs preframed=true coalesced)
            for (int i = 0; i < 200; i++) {
                HorizonPacer.unloadBatch(ctx, ctx, false, prefix, positions);
                drainOutbound(ch);
                HorizonPacer.unloadBatch(ctx, ctx, true, prefix, positions);
                drainOutbound(ch);
            }

            int iters = 2000;
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                HorizonPacer.unloadBatch(ctx, ctx, false, prefix, positions);
                drainOutbound(ch);
            }
            long oldNs = System.nanoTime() - t0;

            long t1 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                HorizonPacer.unloadBatch(ctx, ctx, true, prefix, positions);
                drainOutbound(ch);
            }
            long newNs = System.nanoTime() - t1;

            System.out.printf("FAIR R2-2 (HorizonPacer.unloadBatch 200): old=%.1f ns/burst, new=%.1f ns/burst, speedup=%.2fx%n",
                oldNs / (double) iters, newNs / (double) iters, (double) oldNs / newNs);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    private static void drainOutbound(EmbeddedChannel ch) {
        ch.flush();
        ByteBuf b;
        while ((b = ch.readOutbound()) != null) b.release();
    }
}
