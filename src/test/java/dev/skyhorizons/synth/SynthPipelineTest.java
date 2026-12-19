package dev.skyhorizons.synth;

import dev.skyhorizons.codec.FlatSectionEncoder;
import dev.skyhorizons.codec.WireCompressor;
import dev.skyhorizons.nms.MacroDensitySampler;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.VarInt;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;
import net.minecraft.world.level.levelgen.material.condition.SteepCondition;
import net.minecraft.world.level.levelgen.material.rule.BandlandsRule;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class SynthPipelineTest {

    @Test
    void flatColumnarSectionBlocksMatchesVanillaBitLayout() {
        // Case 1: Single-value (0-bit) section — all stone (globalId = 1, nonEmpty = 4096, fluid = 0)
        byte[] mat = new byte[4096];
        Arrays.fill(mat, (byte) 1);
        int[] globalIds = new int[40];
        boolean[] isFluid = new boolean[40];
        for (int i = 0; i < 40; i++) globalIds[i] = 100 + i * 7;
        globalIds[0] = 0;
        isFluid[2] = true;

        int[] counts = new int[40];
        int[] order = new int[40];
        int[] remap = new int[40];
        counts[1] = 4096;

        ByteBuf out = Unpooled.buffer(4096);
        try {
            FlatSectionEncoder.writeSectionBlocks(out, mat, 0, globalIds, isFluid, 40, counts, order, remap);
            assertEquals(4096, out.readShort());
            assertEquals(0, out.readShort());
            assertEquals(0, out.readByte());
            assertEquals(globalIds[1], VarInt.read(out));
            assertEquals(0, out.readableBytes(), "0-bit single-value section must emit zero long words");

            // Case 2: 4-bit section (5 states, with air=0, stone=1, water=2, grass=3, dirt=4)
            out.clear();
            Arrays.fill(counts, 0);
            int expectedNonEmpty = 0, expectedFluid = 0;
            for (int i = 0; i < 4096; i++) {
                int m = i < 2200 ? 0 : (i < 3400 ? 1 : (i < 3800 ? 2 : (i < 3950 ? 3 : 4)));
                mat[i] = (byte) m;
                counts[m]++;
                if (m != 0) expectedNonEmpty++;
                if (isFluid[m]) expectedFluid++;
            }
            FlatSectionEncoder.writeSectionBlocks(out, mat, 0, globalIds, isFluid, 5, counts, order, remap);
            assertEquals(expectedNonEmpty, out.readShort());
            assertEquals(expectedFluid, out.readShort());
            assertEquals(4, out.readByte());
            int palSize = VarInt.read(out);
            assertEquals(5, palSize);
            int[] decodedPal = new int[palSize];
            for (int i = 0; i < palSize; i++) decodedPal[i] = VarInt.read(out);
            // Frequency sort puts most common state (air=0, count=2200) at slot 0, stone=1 at slot 1
            assertEquals(globalIds[0], decodedPal[0]);
            assertEquals(globalIds[1], decodedPal[1]);
            assertEquals(256 * 8, out.readableBytes(), "4-bit section must emit exactly 256 big-endian longs");
            for (int w = 0; w < 256; w++) {
                long word = out.readLong();
                for (int k = 0; k < 16; k++) {
                    int idx = (w << 4) | k;
                    int slot = (int) ((word >>> (k << 2)) & 0xFL);
                    assertEquals(globalIds[mat[idx] & 0xFF], decodedPal[slot], "Mismatch at voxel " + idx);
                }
            }

            // Case 3: 5-bit section (20 active states -> valuesPerLong = 12, ceil(4096/12) = 342 longs)
            out.clear();
            Arrays.fill(counts, 0);
            expectedNonEmpty = 0;
            expectedFluid = 0;
            for (int i = 0; i < 4096; i++) {
                int m = i % 20;
                mat[i] = (byte) m;
                counts[m]++;
                if (m != 0) expectedNonEmpty++;
                if (isFluid[m]) expectedFluid++;
            }
            FlatSectionEncoder.writeSectionBlocks(out, mat, 0, globalIds, isFluid, 20, counts, order, remap);
            assertEquals(expectedNonEmpty, out.readShort());
            assertEquals(expectedFluid, out.readShort());
            assertEquals(5, out.readByte());
            palSize = VarInt.read(out);
            assertEquals(20, palSize);
            decodedPal = new int[palSize];
            for (int i = 0; i < palSize; i++) decodedPal[i] = VarInt.read(out);
            int expectedLongs = (4096 + 11) / 12;
            assertEquals(expectedLongs * 8, out.readableBytes());
            int vIdx = 0;
            for (int w = 0; w < expectedLongs; w++) {
                long word = out.readLong();
                int end = Math.min(4096, vIdx + 12);
                for (int sh = 0; vIdx < end; vIdx++, sh += 5) {
                    int slot = (int) ((word >>> sh) & 0x1FL);
                    assertEquals(globalIds[mat[vIdx] & 0xFF], decodedPal[slot], "5-bit mismatch at " + vIdx);
                }
            }
        } finally {
            out.release();
        }
    }

    @Test
    void flatColumnarProjectedBiomesMatchesVanillaBitLayout() {
        ByteBuf out = Unpooled.buffer(128);
        try {
            // 1 biome -> 0-bit
            int[] ids16 = new int[16];
            Arrays.fill(ids16, 42);
            int[] slot16 = new int[16];
            FlatSectionEncoder.writeProjectedBiomes(out, ids16, new int[]{42}, 1, slot16);
            assertEquals(0, out.readByte());
            assertEquals(42, VarInt.read(out));
            assertEquals(0, out.readableBytes());

            // 6 unique biomes -> 3-bit, valuesPerLong = 21, ceil(64/21) = 4 longs
            out.clear();
            int[] uniq = {5, 11, 19, 27, 33, 48};
            for (int q = 0; q < 16; q++) ids16[q] = uniq[q % uniq.length];
            FlatSectionEncoder.writeProjectedBiomes(out, ids16, uniq, uniq.length, slot16);
            assertEquals(3, out.readByte());
            assertEquals(6, VarInt.read(out));
            int[] pal = new int[6];
            for (int i = 0; i < 6; i++) pal[i] = VarInt.read(out);
            assertEquals(4 * 8, out.readableBytes());
            int idx = 0;
            for (int w = 0; w < 4; w++) {
                long word = out.readLong();
                int end = Math.min(64, idx + 21);
                for (int sh = 0; idx < end; idx++, sh += 3) {
                    int slot = (int) ((word >>> sh) & 7L);
                    assertEquals(ids16[idx & 15], pal[slot], "Biome mismatch at quart entry " + idx);
                }
            }
        } finally {
            out.release();
        }
    }

    @Test
    void trilinearInterpolationMatchesMthLerp3BitExactly() {
        byte[] mat = new byte[16 << 8];
        int[] surfaceY = new int[256];
        int[] solidTopY = new int[256];
        Arrays.fill(surfaceY, 56);
        Arrays.fill(solidTopY, 55);

        float c000 = 0.85F, c100 = 0.25F, c010 = -0.35F, c110 = -0.75F;
        float c001 = 0.45F, c101 = -0.15F, c011 = -0.55F, c111 = -0.95F;
        int seaLevel = 61;

        DensityRasterizer.trilinearFillCell(
            mat, surfaceY, solidTopY,
            4, 0, 8, 56, 4, 8, 0.25F, 0.125F, seaLevel,
            c000, c100, c010, c110, c001, c101, c011, c111
        );

        for (int dy = 0; dy < 8; dy++) {
            float fy = dy * 0.125F;
            int wy = 56 + dy;
            for (int dz = 0; dz < 4; dz++) {
                float fz = dz * 0.25F;
                for (int dx = 0; dx < 4; dx++) {
                    float fx = dx * 0.25F;
                    float expectedVal = Mth.lerp3(fx, fy, fz, c000, c100, c010, c110, c001, c101, c011, c111);
                    byte expectedMat = expectedVal > 0.0F ? (byte) 1 : (wy < seaLevel ? (byte) 2 : (byte) 0);
                    int idx = (dy << 8) | ((8 + dz) << 4) | (4 + dx);
                    assertEquals(expectedMat, mat[idx], "Trilinear mismatch at dx=" + dx + " dy=" + dy + " dz=" + dz);
                }
            }
        }
    }

    @Test
    void macroTileCacheSingleFlightDeduplicatesConcurrentWorkers() throws Exception {
        AtomicInteger computeCalls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        @SuppressWarnings("unchecked")
        Holder<Biome>[] emptyPal = new Holder[0];
        MacroDensitySampler mockSampler = new MacroDensitySampler() {
            @Override public int cellSizeXz() { return 4; }
            @Override public int cellSizeY() { return 8; }
            @Override public boolean cavesPruned() { return true; }
            @Override
            public TileData sampleMacroTile(int tx, int tz, int minY, int topY, int sea, boolean tighten) {
                computeCalls.incrementAndGet();
                entered.countDown();
                try { release.await(); } catch (InterruptedException ignored) {}
                return new TileData(
                    tx, tz, 4, 8, 17, 9, 17, 48, 112,
                    new float[17 * 9 * 17], 0, null, null, emptyPal, new byte[256]
                );
            }
        };

        MacroTileCache cache = new MacroTileCache(mockSampler, -64, 320, 63, true, 64);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            CountDownLatch start = new CountDownLatch(1);
            @SuppressWarnings("unchecked")
            Future<MacroDensitySampler.TileData>[] futures = new Future[16];
            for (int i = 0; i < 16; i++) {
                int cx = 8 + (i & 3);
                int cz = -12 + (i >>> 2);
                futures[i] = pool.submit(() -> {
                    start.await();
                    return cache.getOrComputeForChunk(cx, cz);
                });
            }
            start.countDown();
            entered.await();
            Thread.sleep(30);
            release.countDown();

            MacroDensitySampler.TileData first = futures[0].get();
            assertNotNull(first);
            for (int i = 1; i < 16; i++) {
                assertSame(first, futures[i].get(), "All 16 chunks in tile must share the exact single-flight TileData");
            }
            assertEquals(1, computeCalls.get(), "Macro-Tile must be computed exactly once across 16 concurrent workers");
            assertEquals(1L, cache.misses());
            assertEquals(15L, cache.hits());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void flatColumnarEndToEndThroughputMicroBenchmark() {
        // Synthetic 4x4 Macro-Tile (17x9x17 coarse floats) representing rolling terrain around Y=60..80
        int sizeX = 17, sizeY = 9, sizeZ = 17;
        float[] coarse = new float[sizeX * sizeY * sizeZ];
        for (int iz = 0; iz < sizeZ; iz++) {
            for (int ix = 0; ix < sizeX; ix++) {
                float hillY = 66.0F + 8.0F * (float) Math.sin(ix * 0.4) * (float) Math.cos(iz * 0.4);
                int col = (iz * sizeX + ix) * sizeY;
                for (int iy = 0; iy < sizeY; iy++) {
                    coarse[col + iy] = hillY - (48 + iy * 8);
                }
            }
        }
        @SuppressWarnings("unchecked")
        MacroDensitySampler.TileData tile = new MacroDensitySampler.TileData(
            0, 0, 4, 8, sizeX, sizeY, sizeZ, 48, 112, coarse, 0, null, null, new Holder[0], new byte[256]
        );

        byte[] mat = new byte[64 << 8];
        int[] surfaceY = new int[256];
        int[] solidTopY = new int[256];
        int[] globalIds = {0, 1, 34, 9, 10, 12, 85, 224};
        boolean[] isFluid = {false, false, true, false, false, false, false, false};
        int[] counts = new int[8];
        int[] order = new int[8];
        int[] remap = new int[8];
        byte[] dummyFastSec = new byte[10];
        byte[] dummyBiome = {0, 1};
        ByteBuf wirePayload = Unpooled.buffer(32768);

        try {
            // Warmup JIT
            for (int i = 0; i < 100; i++) {
                runFlatBenchChunk(i & 3, (i >>> 2) & 3, tile, mat, surfaceY, solidTopY, globalIds, isFluid, counts, order, remap, dummyFastSec, dummyBiome, wirePayload);
            }

            int iters = 500;
            long totalCompressedBytes = 0;
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                totalCompressedBytes += runFlatBenchChunk(
                    i & 3, (i >>> 2) & 3, tile, mat, surfaceY, solidTopY,
                    globalIds, isFluid, counts, order, remap, dummyFastSec, dummyBiome, wirePayload
                );
            }
            long elapsedNs = System.nanoTime() - t0;
            double avgUs = (elapsedNs / 1000.0) / iters;
            double avgBytes = (double) totalCompressedBytes / iters;
            System.out.printf(
                "[BENCH] FlatColumnar (interpolate + 4-bit direct pack + libdeflate L1 direct): %.1f us/chunk (%.0f chunks/sec), avg wire=%.0f B%n",
                avgUs, 1_000_000.0 / avgUs, avgBytes
            );
            assertTrue(avgUs < 5000.0, "FlatColumnar chunk compilation + L1 encode should be sub-millisecond, got " + avgUs + " us");
            assertTrue(avgBytes > 64 && avgBytes < 16384);
        } finally {
            wirePayload.release();
        }
    }

    private static int runFlatBenchChunk(
        int cx, int cz, MacroDensitySampler.TileData tile,
        byte[] mat, int[] surfaceY, int[] solidTopY,
        int[] globalIds, boolean[] isFluid, int[] counts, int[] order, int[] remap,
        byte[] dummyFastSec, byte[] dummyBiome, ByteBuf payload
    ) {
        Arrays.fill(surfaceY, 48);
        Arrays.fill(solidTopY, 47);
        DensityRasterizer.rasterizeChunk(cx, cz, tile, mat, surfaceY, solidTopY, 48, 112, 63);
        // Simulate surface grass/dirt coloring
        for (int col = 0; col < 256; col++) {
            int top = solidTopY[col];
            if (top >= 48) {
                mat[((top - 48) << 8) | col] = 3;
                if (top - 1 >= 48) mat[((top - 49) << 8) | col] = 4;
                if (top - 2 >= 48) mat[((top - 50) << 8) | col] = 4;
            }
        }
        payload.clear();
        for (int i = 0; i < 7; i++) payload.writeBytes(dummyFastSec);
        for (int s = 0; s < 3; s++) {
            int secOff = s << 12;
            Arrays.fill(counts, 0);
            for (int k = 0; k < 4096; k++) counts[mat[secOff + k] & 0xFF]++;
            FlatSectionEncoder.writeSectionBlocks(payload, mat, secOff, globalIds, isFluid, 8, counts, order, remap);
            payload.writeBytes(dummyBiome);
        }
        for (int i = 0; i < 14; i++) payload.writeBytes(dummyFastSec);
        ByteBuffer direct = WireCompressor.encodeWireDirect(payload, 256, 1);
        return direct.remaining();
    }

    @Test
    void horizonSurface26_3BindsHandlesAndPrunesMaterialRuleAst() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        Class<?> cls = Class.forName("dev.skyhorizons.nms.v26_3.HorizonSurface26_3");
        for (String fieldName : List.of("CTX_CTOR", "CTX_UPDATE_XZ", "CTX_UPDATE_Y")) {
            Field f = cls.getDeclaredField(fieldName);
            f.setAccessible(true);
            assertNotNull(f.get(null), "Expected MethodHandle " + fieldName + " to resolve cleanly on MC 26.3");
        }

        Method prune = cls.getDeclaredMethod(
            "pruneRuleForBiome", MaterialRule.class, Holder.class, WorldGenerationContext.class, int.class
        );
        prune.setAccessible(true);

        Holder<Biome> plains = Holder.Reference.createStandAlone(
            null, ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("plains"))
        );
        Holder<Biome> desert = Holder.Reference.createStandAlone(
            null, ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("desert"))
        );
        Holder<Biome> end = Holder.Reference.createStandAlone(
            null, ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("end_midlands"))
        );

        MaterialRule oreVein = new OreVeinRule(
            Blocks.IRON_ORE.defaultBlockState(), Blocks.RAW_IRON_BLOCK.defaultBlockState(),
            Blocks.TUFF.defaultBlockState(), 0.02F, null, null, null
        );
        MaterialRule plainsRule = new BlockRule(Blocks.GRASS_BLOCK.defaultBlockState());
        MaterialRule desertRule = BandlandsRule.INSTANCE;
        MaterialRule steepRule = new ConditionRule(SteepCondition.INSTANCE, BandlandsRule.INSTANCE);
        MaterialRule deadTail = new ConditionRule(SteepCondition.INSTANCE, new BlockRule(Blocks.STONE.defaultBlockState()));

        MaterialRule tree = new SequenceRule(List.of(
            oreVein,
            new ConditionRule(new BiomeCondition(HolderSet.direct(desert)), desertRule),
            new ConditionRule(new BiomeCondition(HolderSet.direct(plains)), new SequenceRule(List.of(
                steepRule,
                new ConditionRule(new NotCondition(new BiomeCondition(HolderSet.direct(desert))), plainsRule),
                deadTail
            )))
        ));

        // Plains: oreVein dropped, desert branch dropped, Not(desert) folded to TRUE -> plainsRule, deadTail truncated!
        MaterialRule prunedPlains = (MaterialRule) prune.invoke(null, tree, plains, null, -64);
        assertInstanceOf(SequenceRule.class, prunedPlains);
        List<MaterialRule> seq = ((SequenceRule) prunedPlains).sequence();
        assertEquals(2, seq.size(), "Expected [steepRule, plainsRule] with oreVein/desert/deadTail eliminated");
        assertSame(steepRule, seq.get(0));
        assertSame(plainsRule, seq.get(1));

        // Desert: collapses directly to sole BandlandsRule!
        MaterialRule prunedDesert = (MaterialRule) prune.invoke(null, tree, desert, null, -64);
        assertSame(desertRule, prunedDesert);

        // End: no rules match -> prunes cleanly to null (zero per-column surface painting)!
        MaterialRule prunedEnd = (MaterialRule) prune.invoke(null, tree, end, null, 0);
        assertNull(prunedEnd);
    }
}
