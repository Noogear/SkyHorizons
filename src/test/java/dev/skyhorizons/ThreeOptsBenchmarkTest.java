package dev.skyhorizons;

import dev.skyhorizons.chunk.ChunkFrame;
import dev.skyhorizons.chunk.SkyChunkEncoder;
import dev.skyhorizons.stream.HorizonPacer;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ThreeOptsBenchmarkTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Biome dummyBiome() {
        return new Biome.BiomeBuilder()
            .hasPrecipitation(true)
            .temperature(0.8f)
            .downfall(0.4f)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build())
            .mobSpawnSettings(MobSpawnSettings.EMPTY)
            .generationSettings(BiomeGenerationSettings.EMPTY)
            .build();
    }

    private static MappedRegistry<Biome> buildBiomeRegistry() {
        var reg = new MappedRegistry<>(Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
        for (String name : List.of("plains", "forest", "river", "desert", "taiga", "mountains")) {
            ResourceKey<Biome> key = ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace(name));
            reg.register(key, dummyBiome(), RegistrationInfo.BUILT_IN);
        }
        reg.freeze();
        return reg;
    }

    @Test
    void benchmarkAllThreeOptimizationsIndividually() throws Exception {
        System.out.println("\n================ INDIVIDUAL OPTIMIZATION BENCHMARKS (C2 WARMED) ================");
        benchOpt1FastNbtParsing();
        benchOpt2PrependerBypass();
        benchOpt3BatchedGlobalBudget();
        System.out.println("===============================================================================\n");
    }

    private void benchOpt1FastNbtParsing() {
        Registry<Biome> biomeReg = buildBiomeRegistry();
        var factory = PalettedContainerFactory.create(new net.minecraft.core.RegistryAccess.ImmutableRegistryAccess(List.of(biomeReg)));
        var blockCodec = factory.blockStatesContainerCodec();
        var biomeCodec = factory.biomeContainerRWCodec();
        var biomeCache = new ConcurrentHashMap<String, Holder<Biome>>(32);

        // 1a. Single-palette air section NBT (encoded via Mojang's own codec!)
        CompoundTag singleBlocks = (CompoundTag) blockCodec.encodeStart(NbtOps.INSTANCE, factory.createForBlockStates()).getOrThrow();

        // 1b. Multi-palette realistic terrain section NBT (12 states including properties)
        PalettedContainer<BlockState> terrain = factory.createForBlockStates();
        BlockState[] states = {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.OAK_LOG.defaultBlockState(),
            Blocks.OAK_LEAVES.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.COAL_ORE.defaultBlockState(),
            Blocks.IRON_ORE.defaultBlockState(),
            Blocks.GRAVEL.defaultBlockState(),
            Blocks.OAK_STAIRS.defaultBlockState().setValue(net.minecraft.world.level.block.StairBlock.FACING, net.minecraft.core.Direction.WEST).setValue(net.minecraft.world.level.block.StairBlock.HALF, net.minecraft.world.level.block.state.properties.Half.TOP)
        };
        Random rnd = new Random(42);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    terrain.set(x, y, z, states[rnd.nextInt(states.length)]);
                }
            }
        }
        CompoundTag multiBlocks = (CompoundTag) blockCodec.encodeStart(NbtOps.INSTANCE, terrain).getOrThrow();

        // 1c. Multi-biome section NBT (4 biomes)
        PalettedContainer<Holder<Biome>> biomes = factory.createForBiomes();
        List<Holder<Biome>> bList = List.of(
            biomeReg.get(ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("plains"))).orElseThrow(),
            biomeReg.get(ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("forest"))).orElseThrow(),
            biomeReg.get(ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("river"))).orElseThrow(),
            biomeReg.get(ResourceKey.create(Registries.BIOME, Identifier.withDefaultNamespace("taiga"))).orElseThrow()
        );
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    biomes.set(x, y, z, bList.get((x + y + z) & 3));
                }
            }
        }
        CompoundTag multiBiomes = (CompoundTag) biomeCodec.encodeStart(NbtOps.INSTANCE, biomes).getOrThrow();

        // Correctness check: bit-for-bit identical block states and biomes
        PalettedContainer<BlockState> dfuSingle = blockCodec.parse(NbtOps.INSTANCE, singleBlocks).getOrThrow();
        PalettedContainer<BlockState> fastSingle = SkyChunkEncoder.parseBlockStatesFast(singleBlocks, factory, blockCodec);
        assertEquals(dfuSingle.get(0, 0, 0), fastSingle.get(0, 0, 0));

        PalettedContainer<BlockState> dfuMulti = blockCodec.parse(NbtOps.INSTANCE, multiBlocks).getOrThrow();
        PalettedContainer<BlockState> fastMulti = SkyChunkEncoder.parseBlockStatesFast(multiBlocks, factory, blockCodec);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(dfuMulti.get(x, y, z), fastMulti.get(x, y, z));
                }
            }
        }

        PalettedContainer<Holder<Biome>> dfuBiome = biomeCodec.parse(NbtOps.INSTANCE, multiBiomes).getOrThrow();
        PalettedContainer<Holder<Biome>> fastBiome = SkyChunkEncoder.parseBiomesFast(multiBiomes, factory, biomeReg, biomeCache, biomeCodec);
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    assertEquals(dfuBiome.get(x, y, z), fastBiome.get(x, y, z));
                }
            }
        }

        // Warmup
        for (int i = 0; i < 5_000; i++) {
            blockCodec.parse(NbtOps.INSTANCE, singleBlocks).getOrThrow();
            SkyChunkEncoder.parseBlockStatesFast(singleBlocks, factory, blockCodec);
            blockCodec.parse(NbtOps.INSTANCE, multiBlocks).getOrThrow();
            SkyChunkEncoder.parseBlockStatesFast(multiBlocks, factory, blockCodec);
            biomeCodec.parse(NbtOps.INSTANCE, multiBiomes).getOrThrow();
            SkyChunkEncoder.parseBiomesFast(multiBiomes, factory, biomeReg, biomeCache, biomeCodec);
        }

        int iters = 30_000;
        long t0 = System.nanoTime();
        long sink = 0;
        for (int i = 0; i < iters; i++) sink += blockCodec.parse(NbtOps.INSTANCE, singleBlocks).getOrThrow().getSerializedSize();
        long dfuSingleNs = (System.nanoTime() - t0) / iters;

        t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) sink += SkyChunkEncoder.parseBlockStatesFast(singleBlocks, factory, blockCodec).getSerializedSize();
        long fastSingleNs = (System.nanoTime() - t0) / iters;

        t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) sink += blockCodec.parse(NbtOps.INSTANCE, multiBlocks).getOrThrow().getSerializedSize();
        long dfuMultiNs = (System.nanoTime() - t0) / iters;

        t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) sink += SkyChunkEncoder.parseBlockStatesFast(multiBlocks, factory, blockCodec).getSerializedSize();
        long fastMultiNs = (System.nanoTime() - t0) / iters;

        t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) sink += biomeCodec.parse(NbtOps.INSTANCE, multiBiomes).getOrThrow().getSerializedSize();
        long dfuBiomeNs = (System.nanoTime() - t0) / iters;

        t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) sink += SkyChunkEncoder.parseBiomesFast(multiBiomes, factory, biomeReg, biomeCache, biomeCodec).getSerializedSize();
        long fastBiomeNs = (System.nanoTime() - t0) / iters;

        assertTrue(sink > 0);
        System.out.printf("[OPT1 NBT] single-palette blocks: DFU=%d ns vs FAST=%d ns (%.2fx faster)%n",
            dfuSingleNs, fastSingleNs, (double) dfuSingleNs / Math.max(1, fastSingleNs));
        System.out.printf("[OPT1 NBT] multi-palette  blocks: DFU=%d ns vs FAST=%d ns (%.2fx faster)%n",
            dfuMultiNs, fastMultiNs, (double) dfuMultiNs / Math.max(1, fastMultiNs));
        System.out.printf("[OPT1 NBT] multi-palette  biomes: DFU=%d ns vs FAST=%d ns (%.2fx faster)%n",
            dfuBiomeNs, fastBiomeNs, (double) dfuBiomeNs / Math.max(1, fastBiomeNs));
        assertTrue(fastSingleNs < dfuSingleNs, "Fast single-palette NBT should beat DFU");
        assertTrue(fastMultiNs < dfuMultiNs, "Fast multi-palette NBT should beat DFU");
        assertTrue(fastBiomeNs < dfuBiomeNs, "Fast multi-palette biomes should beat DFU");
    }

    private void benchOpt2PrependerBypass() {
        byte[] payload = new byte[2048];
        new Random(7).nextBytes(payload);
        int bodyLen = payload.length;
        int prefixLen = VarInt.getByteSize(bodyLen);
        byte[] framed = new byte[prefixLen + bodyLen];
        ByteBuf tmp = Unpooled.wrappedBuffer(framed).writerIndex(0);
        VarInt.write(tmp, bodyLen);
        tmp.writeBytes(payload);

        // Correctness check: verify prepender output matches preframed bytes identically
        EmbeddedChannel verifyCh = new EmbeddedChannel(new Varint21LengthFieldPrepender());
        verifyCh.writeOutbound(Unpooled.copiedBuffer(payload));
        ByteBuf out1 = verifyCh.readOutbound();
        byte[] viaPrepender = new byte[out1.readableBytes()];
        out1.readBytes(viaPrepender);
        out1.release();
        verifyCh.finishAndReleaseAll();
        assertArrayEquals(framed, viaPrepender, "Preframed wire bytes must match Varint21LengthFieldPrepender exactly");

        // Benchmark sink handler at head (releases immediately to measure pipeline + prepender overhead)
        AtomicLong sinkBytes = new AtomicLong();
        ChannelOutboundHandlerAdapter sink = new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                if (msg instanceof ByteBuf b) {
                    sinkBytes.addAndGet(b.readableBytes());
                    b.release();
                }
                promise.setSuccess();
            }
        };
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("sink", sink);
        ch.pipeline().addLast("prepender", new Varint21LengthFieldPrepender());
        ChannelHandlerContext prepCtx = ch.pipeline().context("prepender");

        // Warmup
        for (int i = 0; i < 20_000; i++) {
            ByteBuf b1 = ch.alloc().ioBuffer(bodyLen, bodyLen);
            b1.writeBytes(payload);
            ch.writeOutbound(b1);

            ByteBuf b2 = ch.alloc().ioBuffer(framed.length, framed.length);
            b2.writeBytes(framed);
            prepCtx.write(b2);
        }

        int iters = 200_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            ByteBuf b = ch.alloc().ioBuffer(bodyLen, bodyLen);
            b.writeBytes(payload);
            ch.writeOutbound(b);
        }
        long viaPrepNs = (System.nanoTime() - t0) / iters;

        t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            ByteBuf b = ch.alloc().ioBuffer(framed.length, framed.length);
            b.writeBytes(framed);
            prepCtx.write(b);
        }
        long bypassNs = (System.nanoTime() - t0) / iters;

        ch.finishAndReleaseAll();
        assertTrue(sinkBytes.get() > 0);
        System.out.printf("[OPT2 NETTY] 2KB chunk write: viaPrepender=%d ns vs preframedBypass=%d ns (%.2fx faster)%n",
            viaPrepNs, bypassNs, (double) viaPrepNs / Math.max(1, bypassNs));
        assertTrue(bypassNs < viaPrepNs, "Preframed prepender bypass should beat Varint21LengthFieldPrepender");
    }

    private void benchOpt3BatchedGlobalBudget() throws Exception {
        int threads = 8;
        int sendsPerThread = 200_000;
        int chunkBytes = 3072;

        // Warm up several rounds so the reflective call site is C2-compiled before measuring.
        for (int i = 0; i < 4; i++) {
            runBudgetBench(threads, 50_000, chunkBytes, false);
            runBudgetBench(threads, 50_000, chunkBytes, true);
        }

        // Take the best of several rounds to filter GC/JIT/scheduler noise on shared machines.
        long perSendNs = Long.MAX_VALUE;
        long batchedNs = Long.MAX_VALUE;
        for (int round = 0; round < 4; round++) {
            perSendNs = Math.min(perSendNs, runBudgetBench(threads, sendsPerThread, chunkBytes, false));
            batchedNs = Math.min(batchedNs, runBudgetBench(threads, sendsPerThread, chunkBytes, true));
        }

        System.out.printf("[OPT3 BUDGET] %d threads x %d sends: perSendCAS=%.1f ms vs 32KiB-batch=%.1f ms (%.2fx faster)%n",
            threads, sendsPerThread, perSendNs / 1e6, batchedNs / 1e6, (double) perSendNs / Math.max(1, batchedNs));
        assertTrue(batchedNs < perSendNs, "32 KiB batched global claim should beat per-send CAS under contention");
    }

    private long runBudgetBench(int threads, int sendsPerThread, int chunkBytes, boolean batched) throws Exception {
        // Large rate so budget never stalls, isolating atomic CAS contention
        var budget = new HorizonPacer.Budget(1_000_000_000_000L);
        var spendMethod = HorizonPacer.Budget.class.getDeclaredMethod("spend", int.class, long.class);
        spendMethod.setAccessible(true);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Thread> workers = new ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
            workers.add(new Thread(() -> {
                try {
                    start.await();
                    long now = System.nanoTime();
                    int claimed = 0;
                    for (int i = 0; i < sendsPerThread; i++) {
                        if (batched) {
                            if (claimed < chunkBytes) {
                                int batch = Math.max(chunkBytes - claimed, 32 * 1024);
                                if ((boolean) spendMethod.invoke(budget, batch, now)) {
                                    claimed += batch;
                                }
                            }
                            claimed -= chunkBytes;
                        } else {
                            spendMethod.invoke(budget, chunkBytes, now);
                        }
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    done.countDown();
                }
            }));
        }
        for (Thread w : workers) w.start();
        long t0 = System.nanoTime();
        start.countDown();
        done.await();
        return System.nanoTime() - t0;
    }
}
