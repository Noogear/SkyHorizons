package dev.skyhorizons;

import dev.skyhorizons.chunk.*;
import dev.skyhorizons.stream.*;
import dev.skyhorizons.farplayer.*;
import dev.skyhorizons.nms.*;
import dev.skyhorizons.integration.*;
import dev.skyhorizons.command.*;
import dev.skyhorizons.listener.*;

import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class ComparativeBenchmarkTest {
    private static LevelHeightAccessor heightAccessor;
    private static PalettedContainerFactory containerFactory;
    private static Holder<Biome> plainsHolder;

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        heightAccessor = createMinimalServerLevel();
        // Build minimal biome registry holder + PalettedContainerFactory for unit & stress benchmarks.
        var biomeKey = Biomes.PLAINS;
        var biomeRegistry = new net.minecraft.core.MappedRegistry<>(Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
        var dummyBiome = new Biome.BiomeBuilder()
            .hasPrecipitation(true).temperature(0.8f).downfall(0.4f)
            .specialEffects(new net.minecraft.world.level.biome.BiomeSpecialEffects.Builder().waterColor(0x3f76e4).build())
            .mobSpawnSettings(net.minecraft.world.level.biome.MobSpawnSettings.EMPTY)
            .generationSettings(net.minecraft.world.level.biome.BiomeGenerationSettings.EMPTY)
            .build();
        biomeRegistry.register(biomeKey, dummyBiome, net.minecraft.core.RegistrationInfo.BUILT_IN);
        biomeRegistry.freeze();
        plainsHolder = biomeRegistry.getOrThrow(biomeKey);
        var regAccess = new net.minecraft.core.RegistryAccess.ImmutableRegistryAccess(List.of(biomeRegistry));
        containerFactory = PalettedContainerFactory.create(regAccess);
    }


    private static net.minecraft.server.level.ServerLevel createMinimalServerLevel() {
        try {
            var f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            var unsafe = (sun.misc.Unsafe) f.get(null);
            var level = (net.minecraft.server.level.ServerLevel) unsafe.allocateInstance(net.minecraft.server.level.ServerLevel.class);
            var dimType = new net.minecraft.world.level.dimension.DimensionType(
                false, true, false, false, 1.0, -64, 384, 384,
                net.minecraft.core.HolderSet.empty(), 0.0f,
                new net.minecraft.world.level.dimension.DimensionType.MonsterSettings(
                    net.minecraft.util.valueproviders.UniformInt.of(0, 7), 0),
                net.minecraft.world.level.dimension.DimensionType.Skybox.OVERWORLD,
                net.minecraft.world.level.CardinalLighting.Type.DEFAULT,
                net.minecraft.world.attribute.EnvironmentAttributeMap.EMPTY,
                net.minecraft.core.HolderSet.empty(),
                Optional.empty());
            var holder = Holder.direct(dimType);
            for (Class<?> c = net.minecraft.world.level.Level.class; c != null; c = c.getSuperclass()) {
                for (var field : c.getDeclaredFields()) {
                    if (field.getType() == Holder.class && field.getName().contains("dimensionType")) {
                        field.setAccessible(true);
                        field.set(level, holder);
                    }
                }
            }
            for (Class<?> c = net.minecraft.world.level.Level.class; c != null; c = c.getSuperclass()) {
                for (var field : c.getDeclaredFields()) {
                    if (field.getName().equals("chunkPacketBlockController")) {
                        field.setAccessible(true);
                        field.set(level, io.papermc.paper.antixray.ChunkPacketBlockController.NO_OPERATION_INSTANCE);
                    } else if (field.getName().equals("minY")) { field.setAccessible(true); field.setInt(level, -64); }
                    else if (field.getName().equals("height")) { field.setAccessible(true); field.setInt(level, 384); }
                    else if (field.getName().equals("maxY")) { field.setAccessible(true); field.setInt(level, 319); }
                    else if (field.getName().equals("minSectionY")) { field.setAccessible(true); field.setInt(level, -4); }
                    else if (field.getName().equals("maxSectionY")) { field.setAccessible(true); field.setInt(level, 19); }
                    else if (field.getName().equals("sectionsCount")) { field.setAccessible(true); field.setInt(level, 24); }
                }
            }
            return level;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static CompoundTag buildRealisticOverworldChunkTag(int x, int z) {
        var root = new CompoundTag();
        root.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        root.putInt("xPos", x);
        root.putInt("zPos", z);
        root.putInt("yPos", -4);
        root.putString("Status", "minecraft:full");
        root.putBoolean("isLightOn", true);
        root.putInt(SaveUtil.STARLIGHT_VERSION_TAG, SaveUtil.getLightVersion());
        root.putLong("LastUpdate", 123456L);
        root.putLong("InhabitedTime", 7890L);

        var blockCodec = containerFactory.blockStatesContainerCodec();
        var biomeCodec = containerFactory.biomeContainerRWCodec();
        var sections = new ListTag();
        byte[] lightBytes = new byte[2048];
        Arrays.fill(lightBytes, (byte) 0xFF);

        for (int sy = -4; sy < 20; sy++) {
            var secTag = new CompoundTag();
            secTag.putByte("Y", (byte) sy);
            var blocks = containerFactory.createForBlockStates();
            if (sy < 4) {
                for (int i = 0; i < 4096; i++) {
                    int bx = i & 15, bz = (i >> 4) & 15, by = i >> 8;
                    BlockState st = (i % 97 == 0) ? Blocks.DIAMOND_ORE.defaultBlockState()
                        : (i % 31 == 0) ? Blocks.IRON_ORE.defaultBlockState()
                        : (sy < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState());
                    blocks.set(bx, by, bz, st);
                }
            } else if (sy == 4) {
                for (int bz = 0; bz < 16; bz++)
                    for (int bx = 0; bx < 16; bx++)
                        blocks.set(bx, 0, bz, Blocks.GRASS_BLOCK.defaultBlockState());
            }
            var biomes = containerFactory.createForBiomes();
            secTag.put("block_states", blockCodec.encodeStart(NbtOps.INSTANCE, blocks).getOrThrow());
            secTag.put("biomes", biomeCodec.encodeStart(NbtOps.INSTANCE, biomes).getOrThrow());
            secTag.putByteArray(SerializableChunkData.SKY_LIGHT_TAG, lightBytes.clone());
            secTag.putByteArray(SerializableChunkData.BLOCK_LIGHT_TAG, lightBytes.clone());
            secTag.putInt(SaveUtil.SKYLIGHT_STATE_TAG, 2);
            secTag.putInt(SaveUtil.BLOCKLIGHT_STATE_TAG, 2);
            sections.add(secTag);
        }
        root.put(SerializableChunkData.SECTIONS_TAG, sections);

        // Heightmaps (5 types, like real vanilla chunks)
        var heightmaps = new CompoundTag();
        long[] hm = new long[37];
        Arrays.fill(hm, 0x0101010101010101L);
        for (Heightmap.Types t : List.of(
            Heightmap.Types.WORLD_SURFACE, Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, Heightmap.Types.OCEAN_FLOOR,
            Heightmap.Types.WORLD_SURFACE_WG)) {
            heightmaps.put(t.getSerializationKey(), new LongArrayTag(hm.clone()));
        }
        root.put(SerializableChunkData.HEIGHTMAPS_TAG, heightmaps);

        // Realistic non-visual metadata that SerializableChunkData.parse() wastes CPU parsing:
        var blockTicks = new ListTag();
        for (int i = 0; i < 24; i++) {
            var tick = new CompoundTag();
            tick.putString("i", "minecraft:water");
            tick.putInt("p", 0);
            tick.putInt("t", 5);
            tick.putInt("x", x * 16 + (i & 15));
            tick.putInt("y", 64);
            tick.putInt("z", z * 16 + (i >> 4));
            blockTicks.add(tick);
        }
        root.put("block_ticks", blockTicks);
        root.put("fluid_ticks", blockTicks.copy());

        var postProc = new ListTag();
        for (int i = 0; i < 24; i++) postProc.add(new ListTag());
        root.put("PostProcessing", postProc);

        var structures = new CompoundTag();
        var starts = new CompoundTag();
        var refs = new CompoundTag();
        refs.put("minecraft:mineshaft", new LongArrayTag(new long[]{1L, 2L, 3L}));
        refs.put("minecraft:stronghold", new LongArrayTag(new long[]{4L}));
        structures.put("starts", starts);
        structures.put("References", refs);
        root.put("structures", structures);

        var entities = new ListTag();
        for (int i = 0; i < 12; i++) {
            var ent = new CompoundTag();
            ent.putString("id", "minecraft:zombie");
            entities.add(ent);
        }
        root.put("entities", entities);
        root.put("block_entities", new ListTag());
        return root;
    }

    @Test
    void benchmark1_DirectNbtVsSerializableChunkDataParse() throws Exception {
        CompoundTag sample = buildRealisticOverworldChunkTag(12, -7);
        var blockCodec = containerFactory.blockStatesContainerCodec();
        var biomeCodec = containerFactory.biomeContainerRWCodec();

        // 1. Functional equivalence check
        var legacy = SerializableChunkData.parse(heightAccessor, containerFactory, sample);
        assertNotNull(legacy);
        long legacyNonNullSections = legacy.sectionData().stream().filter(sd -> sd.chunkSection() != null).count();
        assertEquals(24, legacyNonNullSections);
        var snap = new SkyChunkEncoder.Snapshot(24);
        boolean nonEmpty = SkyChunkEncoder.extractSectionsDirect(sample, snap, true, -4, 24, true,
            containerFactory, blockCodec, biomeCodec);
        SkyChunkEncoder.extractHeightmapsDirect(sample, snap.heights);
        assertTrue(nonEmpty);
        assertEquals(2, snap.heights.size());
        assertTrue(snap.heights.containsKey(Heightmap.Types.WORLD_SURFACE));
        assertTrue(snap.heights.containsKey(Heightmap.Types.MOTION_BLOCKING));
        assertEquals(Blocks.DIAMOND_ORE.defaultBlockState(), snap.sections[0].getBlockState(0, 0, 0));
        assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(), snap.sections[8].getBlockState(0, 0, 0));

        // 2. Warmup
        for (int i = 0; i < 60; i++) {
            SerializableChunkData.parse(heightAccessor, containerFactory, sample);
            var s = new SkyChunkEncoder.Snapshot(24);
            SkyChunkEncoder.extractSectionsDirect(sample, s, true, -4, 24, true,
                containerFactory, blockCodec, biomeCodec);
            SkyChunkEncoder.extractHeightmapsDirect(sample, s.heights);
        }

        // 3. Single-thread comparative stress (500 full 24-section Overworld chunks)
        int iters = 500;
        long t0 = System.nanoTime();
        long oldCheck = 0;
        for (int i = 0; i < iters; i++) {
            var d = SerializableChunkData.parse(heightAccessor, containerFactory, sample);
            oldCheck += d.sectionData().size();
        }
        long oldNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        long newCheck = 0;
        for (int i = 0; i < iters; i++) {
            var s = new SkyChunkEncoder.Snapshot(24);
            if (SkyChunkEncoder.extractSectionsDirect(sample, s, true, -4, 24, true,
                containerFactory, blockCodec, biomeCodec)) newCheck++;
            SkyChunkEncoder.extractHeightmapsDirect(sample, s.heights);
        }
        long newNs = System.nanoTime() - t1;

        assertTrue(oldCheck > 0 && newCheck == iters);
        double oldMs = oldNs / 1e6;
        double newMs = newNs / 1e6;
        double speedup = (double) oldNs / newNs;
        System.out.printf(
            "[BENCH-1 NBT Parse 1T x%d] OLD SerializableChunkData.parse=%.1f ms (%.0f chunks/s) | NEW Direct=%.1f ms (%.0f chunks/s) | Speedup=%.2fx%n",
            iters, oldMs, iters / (oldNs / 1e9), newMs, iters / (newNs / 1e9), speedup);

        // 4. Multi-thread comparative stress (4 worker threads x 250 chunks = 1000 chunks)
        int threads = 4, perThread = 250;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            long mt0 = System.nanoTime();
            var oldTasks = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) {
                oldTasks.add(pool.submit(() -> {
                    for (int i = 0; i < perThread; i++)
                        SerializableChunkData.parse(heightAccessor, containerFactory, sample);
                }));
            }
            for (var f : oldTasks) f.get();
            long mtOldNs = System.nanoTime() - mt0;

            long mt1 = System.nanoTime();
            var newTasks = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) {
                newTasks.add(pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        var s = new SkyChunkEncoder.Snapshot(24);
                        SkyChunkEncoder.extractSectionsDirect(sample, s, true, -4, 24, true,
                            containerFactory, blockCodec, biomeCodec);
                        SkyChunkEncoder.extractHeightmapsDirect(sample, s.heights);
                    }
                }));
            }
            for (var f : newTasks) f.get();
            long mtNewNs = System.nanoTime() - mt1;

            int total = threads * perThread;
            System.out.printf(
                "[BENCH-1 NBT Parse 4T x%d] OLD=%.1f ms (%.0f chunks/s) | NEW=%.1f ms (%.0f chunks/s) | Speedup=%.2fx%n",
                total, mtOldNs / 1e6, total / (mtOldNs / 1e9), mtNewNs / 1e6, total / (mtNewNs / 1e9),
                (double) mtOldNs / mtNewNs);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void benchmark2_CylindricalVsSquareRadiusAndViewMoveStress() {
        for (int r : new int[]{16, 32, 48, 64}) {
            int square = (2 * r + 1) * (2 * r + 1);
            int innerSq = (2 * 8 + 1) * (2 * 8 + 1);
            int oldHorizon = square - innerSq;

            long[] cyl = ChunkOrder.offsets(r, 1);
            int cylInner = ChunkOrder.startCursor(cyl, 8);
            int newHorizon = cyl.length - cylInner;
            double savedPct = 100.0 * (oldHorizon - newHorizon) / oldHorizon;
            System.out.printf(
                "[BENCH-2 Radius=%2d (inner=8)] Square=%5d (horizon=%5d) | Cylindrical=%5d (horizon=%5d) | Horizon Saved=%.1f%%%n",
                r, square, oldHorizon, cyl.length, newHorizon, savedPct);
            assertTrue(savedPct > 20.0, "Cylindrical should cut >20% horizon chunks");
        }

        // Simulate 100 players walking 50 chunks each at radius=32
        long t0 = System.nanoTime();
        long totalVisited = 0;
        for (int p = 0; p < 100; p++) {
            var view = new ChunkView();
            long[] offsets = ChunkOrder.offsets(32, 1);
            int start = ChunkOrder.startCursor(offsets, 8);
            for (int step = 0; step < 50; step++) {
                view.move(step, 0, 32, 8);
                for (int i = start; i < offsets.length; i++) {
                    long off = offsets[i];
                    long pos = HorizonPacer.key(step + (int) off, (int) (off >> 32));
                    if (view.missing(pos)) {
                        view.markSent(pos, 123L, true);
                        totalVisited++;
                    }
                }
            }
        }
        long elapsedNs = System.nanoTime() - t0;
        System.out.printf(
            "[BENCH-2 View Move Stress 100 players x 50 moves @R=32] %.1f ms total (%.3f ms/move, %d new chunks tracked)%n",
            elapsedNs / 1e6, elapsedNs / 1e6 / 5000.0, totalVisited);
    }

    @Test
    void benchmark3_AntiXrayIntegratedCompactorCorrectnessAndStress() {
        int regSize = Block.BLOCK_STATE_REGISTRY.size();
        boolean[] hidden = new boolean[regSize];
        for (Block b : List.of(Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE, Blocks.IRON_ORE,
            Blocks.DEEPSLATE_IRON_ORE, Blocks.GOLD_ORE, Blocks.ANCIENT_DEBRIS)) {
            for (BlockState s : b.getStateDefinition().getPossibleStates()) {
                hidden[Block.BLOCK_STATE_REGISTRY.getId(s)] = true;
            }
        }
        var antiXray = new SectionCompactor.AntiXray(hidden, 64,
            Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState());

        // Case A: Underground section (y=-32..-17, sectionY=-2) -> ores replaced with DEEPSLATE, stripped=true
        var underground = new LevelChunkSection(containerFactory);
        for (int y = 0; y < 16; y++)
            for (int z = 0; z < 16; z++)
                for (int x = 0; x < 16; x++)
                    underground.setBlockState(x, y, z,
                        ((x + y + z) % 13 == 0) ? Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState()
                            : Blocks.DEEPSLATE.defaultBlockState(), false);
        assertTrue(SectionCompactor.compactAndObfuscate(underground, -2, antiXray));
        // Every single ore became DEEPSLATE, so the entire section collapses to SingleValuePalette (bits=0)!
        assertEquals(0, underground.getStates().data.storage().getBits());
        assertEquals(Blocks.DEEPSLATE.defaultBlockState(), underground.getBlockState(0, 0, 0));

        // Case B: Section straddling maxBlockHeight=64 (sectionY=3 -> y=48..63 affected; sectionY=4 -> y=64..79 unaffected)
        var aboveMax = new LevelChunkSection(containerFactory);
        aboveMax.setBlockState(0, 0, 0, Blocks.DIAMOND_ORE.defaultBlockState(), false);
        assertFalse(SectionCompactor.compactAndObfuscate(aboveMax, 4, antiXray));
        assertEquals(Blocks.DIAMOND_ORE.defaultBlockState(), aboveMax.getBlockState(0, 0, 0));

        // Case C: SingleValuePalette full of diamond ore -> replaced with STONE above y=0
        var solidOre = new LevelChunkSection(
            new PalettedContainer<>(Blocks.DIAMOND_ORE.defaultBlockState(), containerFactory.blockStatesStrategy()),
            containerFactory.createForBiomes());
        assertTrue(SectionCompactor.compactAndObfuscate(solidOre, 1, antiXray));
        assertEquals(Blocks.STONE.defaultBlockState(), solidOre.getBlockState(5, 5, 5));

        // Case D: Stress benchmark — 5,000 mixed sections: pure compact() vs compactAndObfuscate()
        LevelChunkSection templateSec = new LevelChunkSection(containerFactory);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState st = (x == 0 && y % 4 == 0) ? Blocks.DIAMOND_ORE.defaultBlockState()
                        : (z == 0 && y % 3 == 0) ? Blocks.IRON_ORE.defaultBlockState()
                        : (y < 4) ? Blocks.GRAVEL.defaultBlockState()
                        : Blocks.STONE.defaultBlockState();
                    templateSec.setBlockState(x, y, z, st, false);
                }
            }
        }
        int sectionsCount = 5000;
        LevelChunkSection[] plainSet = new LevelChunkSection[sectionsCount];
        LevelChunkSection[] xraySet = new LevelChunkSection[sectionsCount];
        for (int i = 0; i < sectionsCount; i++) {
            plainSet[i] = templateSec.copy();
            xraySet[i] = templateSec.copy();
        }
        // Warmup
        for (int i = 0; i < 200; i++) {
            SectionCompactor.compact(templateSec.copy());
            SectionCompactor.compactAndObfuscate(templateSec.copy(), 1, antiXray);
        }

        long p0 = System.nanoTime();
        for (int i = 0; i < sectionsCount; i++) SectionCompactor.compact(plainSet[i]);
        long plainNs = System.nanoTime() - p0;

        long x0 = System.nanoTime();
        int obfCount = 0;
        for (int i = 0; i < sectionsCount; i++) {
            if (SectionCompactor.compactAndObfuscate(xraySet[i], 1, antiXray)) obfCount++;
        }
        long xrayNs = System.nanoTime() - x0;

        assertEquals(sectionsCount, obfCount);
        System.out.printf(
            "[BENCH-3 SectionCompactor x%d] Plain=%.1f ms (%.2f us/sec) | With AntiXray=%.1f ms (%.2f us/sec) | Delta=%.2f us/sec%n",
            sectionsCount, plainNs / 1e6, plainNs / 1e3 / sectionsCount,
            xrayNs / 1e6, xrayNs / 1e3 / sectionsCount,
            (xrayNs - plainNs) / 1e3 / sectionsCount);
    }
}
