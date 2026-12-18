package dev.skyhorizons.chunk;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class OptimizationExploreBenchmarkTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // --- Optimization 1: Production ChunkFrame.fingerprint (Split-Lane CRC32C) vs Old (CRC32 + CRC32C) ---
    @Test
    void benchOpt1_Fingerprint() {
        int size = 48 * 1024; // Typical 48 KiB encoded natural chunk
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.directBuffer(size);
        try {
            Random rng = new Random(42);
            byte[] data = new byte[size];
            rng.nextBytes(data);
            buf.writeBytes(data);

            CRC32 crc32 = new CRC32();
            CRC32C crc32c = new CRC32C();

            long sink = 0;
            for (int i = 0; i < 3000; i++) {
                sink ^= oldFingerprint(buf, crc32, crc32c);
                sink ^= ChunkFrame.fingerprint(buf);
            }

            int iters = 20000;
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                sink ^= oldFingerprint(buf, crc32, crc32c);
            }
            long oldNs = System.nanoTime() - t0;

            long t1 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                sink ^= ChunkFrame.fingerprint(buf);
            }
            long newNs = System.nanoTime() - t1;

            // Verify sensitivity to single-byte flip in first half, second half, and determinism
            long base = ChunkFrame.fingerprint(buf);
            buf.setByte(100, buf.getByte(100) ^ 1);
            assertNotEquals(base, ChunkFrame.fingerprint(buf));
            buf.setByte(100, buf.getByte(100) ^ 1);
            buf.setByte(size - 100, buf.getByte(size - 100) ^ 1);
            assertNotEquals(base, ChunkFrame.fingerprint(buf));
            buf.setByte(size - 100, buf.getByte(size - 100) ^ 1);
            assertEquals(base, ChunkFrame.fingerprint(buf));

            System.out.printf("OPT 1 (ChunkFrame.fingerprint 48KiB): old=%.1f ns/op, new=%.1f ns/op, speedup=%.2fx (sink=%d)%n",
                oldNs / (double) iters, newNs / (double) iters, (double) oldNs / newNs, sink & 1);
        } finally {
            buf.release();
        }
    }

    private static long oldFingerprint(ByteBuf data, CRC32 crc32, CRC32C crc32c) {
        crc32.reset();
        crc32c.reset();
        ByteBuffer nio = data.nioBuffer();
        crc32.update(nio);
        nio.rewind();
        crc32c.update(nio);
        long hash = (crc32.getValue() << 32) | crc32c.getValue();
        return hash == 0 || hash == 1 || hash == Long.MIN_VALUE ? 2L : hash;
    }

    // --- Optimization 2: Production SectionCompactor.packRemapped vs Old SimpleBitStorage.set ---
    @Test
    void benchOpt2_WordLevelBitPacking() {
        runBitPackBench("SPARSE (60% zeros)", 60);
        runBitPackBench("DENSE  (15% zeros)", 15);
    }

    private static void runBitPackBench(String label, int zeroPct) {
        int[] unpacked = new int[4096];
        int[] remap = new int[256];
        Random rng = new Random(123 + zeroPct);
        for (int i = 0; i < 256; i++) remap[i] = i;

        for (int bits : new int[]{4, 5, 6, 7, 8}) {
            int maxVal = (1 << bits) - 1;
            for (int i = 0; i < 4096; i++) {
                unpacked[i] = rng.nextInt(100) < zeroPct ? 0 : (1 + rng.nextInt(Math.min(maxVal, 200)));
            }

            SimpleBitStorage ref = new SimpleBitStorage(bits, 4096);
            SimpleBitStorage fast = new SimpleBitStorage(bits, 4096);

            packOld(ref, unpacked, remap);
            SectionCompactor.BitWords.packRemapped(fast, bits, unpacked, remap);
            assertArrayEquals(ref.getRaw(), fast.getRaw(), "Mismatch at " + label + " bits=" + bits);

            for (int i = 0; i < 3000; i++) {
                packOld(ref, unpacked, remap);
                SectionCompactor.BitWords.packRemapped(fast, bits, unpacked, remap);
            }

            int iters = 25000;
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) packOld(ref, unpacked, remap);
            long oldNs = System.nanoTime() - t0;

            long t1 = System.nanoTime();
            for (int i = 0; i < iters; i++) SectionCompactor.BitWords.packRemapped(fast, bits, unpacked, remap);
            long newNs = System.nanoTime() - t1;

            System.out.printf("OPT 2 (packRemapped %s bits=%d): old=%.1f ns/sec, new=%.1f ns/sec, speedup=%.2fx%n",
                label, bits, oldNs / (double) iters, newNs / (double) iters, (double) oldNs / newNs);
        }
    }

    private static void packOld(BitStorage dst, int[] unpacked, int[] remap) {
        for (int i = 0; i < 4096; i++) {
            int nid = remap[unpacked[i]];
            if (nid != 0) dst.set(i, nid);
        }
    }

    // --- Optimization 3: SectionCompactor 4-bit Direct Count (fast bail) & Direct 4->4 Remap (zero unpack) ---
    @Test
    void benchOpt3_Direct4BitCountAndRemap() {
        SimpleBitStorage src = new SimpleBitStorage(4, 4096);
        Random rng = new Random(999);
        for (int i = 0; i < 4096; i++) {
            src.set(i, rng.nextInt(10) < 5 ? 3 : rng.nextInt(12));
        }
        int origSize = 12;
        int[] remap = new int[16];
        for (int i = 0; i < 16; i++) remap[i] = (i == 3 ? 0 : (i == 0 ? 3 : i)) & 0xF;

        int[] unpacked = new int[4096];
        int[] countsOld = new int[16];
        int[] countsNew = new int[16];
        SimpleBitStorage dstOld = new SimpleBitStorage(4, 4096);
        SimpleBitStorage dstNew = new SimpleBitStorage(4, 4096);

        // Verify bit-exactness of direct count
        oldUnpackAndCount(src, origSize, unpacked, countsOld);
        Arrays.fill(countsNew, 0);
        SectionCompactor.BitWords.count4Bit(src.getRaw(), countsNew);
        assertArrayEquals(countsOld, countsNew, "4-bit direct count mismatch");

        // Verify bit-exactness of direct 4->4 remap
        packOld(dstOld, unpacked, remap);
        SectionCompactor.BitWords.remap4Bit(src.getRaw(), dstNew.getRaw(), origSize, remap);
        assertArrayEquals(dstOld.getRaw(), dstNew.getRaw(), "4-bit direct remap mismatch");

        // Warmup
        int sink = 0;
        for (int i = 0; i < 3000; i++) {
            oldUnpackAndCount(src, origSize, unpacked, countsOld);
            Arrays.fill(countsNew, 0);
            SectionCompactor.BitWords.count4Bit(src.getRaw(), countsNew);
            packOld(dstOld, unpacked, remap);
            SectionCompactor.BitWords.remap4Bit(src.getRaw(), dstNew.getRaw(), origSize, remap);
            sink += countsOld[0] ^ countsNew[0];
        }

        int iters = 30000;
        // 3a. Already-compact section (count + bail)
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            oldUnpackAndCount(src, origSize, unpacked, countsOld);
            sink += countsOld[3];
        }
        long oldCountNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            Arrays.fill(countsNew, 0);
            SectionCompactor.BitWords.count4Bit(src.getRaw(), countsNew);
            sink += countsNew[3];
        }
        long newCountNs = System.nanoTime() - t1;

        // 3b. Fragmented 4-bit section (count + remap)
        long t2 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            oldUnpackAndCount(src, origSize, unpacked, countsOld);
            packOld(dstOld, unpacked, remap);
        }
        long oldFullNs = System.nanoTime() - t2;

        long t3 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            Arrays.fill(countsNew, 0);
            SectionCompactor.BitWords.count4Bit(src.getRaw(), countsNew);
            SectionCompactor.BitWords.remap4Bit(src.getRaw(), dstNew.getRaw(), origSize, remap);
        }
        long newFullNs = System.nanoTime() - t3;

        System.out.printf("OPT 3a (4-bit already-compact count): old=%.1f ns/sec, new=%.1f ns/sec, speedup=%.2fx (sink=%d)%n",
            oldCountNs / (double) iters, newCountNs / (double) iters, (double) oldCountNs / newCountNs, sink & 1);
        System.out.printf("OPT 3b (4-bit count+remap total):     old=%.1f ns/sec, new=%.1f ns/sec, speedup=%.2fx%n",
            oldFullNs / (double) iters, newFullNs / (double) iters, (double) oldFullNs / newFullNs);
    }

    private static void oldUnpackAndCount(BitStorage storage, int origSize, int[] unpacked, int[] counts) {
        Arrays.fill(counts, 0, origSize, 0);
        storage.unpack(unpacked);
        for (int i = 0; i < 4096; i++) {
            int id = unpacked[i];
            if (id >= 0 && id < origSize) counts[id]++;
        }
    }
}
